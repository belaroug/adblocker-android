package com.adblocker.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * قاعدة بيانات SQLite للإحصائيات اليومية وسجل الحجب والقوائم اليدوية.
 */
public class StatsDbHelper extends SQLiteOpenHelper {

    private static final String DB_NAME = "adblocker_stats.db";
    private static final int DB_VERSION = 1;

    public static final int RULE_WHITELIST = 0;
    public static final int RULE_BLACKLIST = 1;

    private static final String TABLE_DAILY = "daily_stats";
    private static final String TABLE_LOGS = "blocked_logs";
    private static final String TABLE_RULES = "user_rules";

    private static StatsDbHelper instance;

    public static synchronized StatsDbHelper getInstance(Context context) {
        if (instance == null) {
            instance = new StatsDbHelper(context.getApplicationContext());
        }
        return instance;
    }

    public static class DayStat {
        public final String date;
        public final String dayLabel;
        public final int blocked;
        public final int allowed;

        public DayStat(String date, String dayLabel, int blocked, int allowed) {
            this.date = date;
            this.dayLabel = dayLabel;
            this.blocked = blocked;
            this.allowed = allowed;
        }
    }

    public static class DomainCount {
        public final String domain;
        public final int count;

        public DomainCount(String domain, int count) {
            this.domain = domain;
            this.count = count;
        }
    }

    private StatsDbHelper(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + TABLE_DAILY + " ("
                + "date TEXT PRIMARY KEY,"
                + "blocked_count INTEGER NOT NULL DEFAULT 0,"
                + "allowed_count INTEGER NOT NULL DEFAULT 0)");

        db.execSQL("CREATE TABLE " + TABLE_LOGS + " ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "domain TEXT NOT NULL,"
                + "timestamp INTEGER NOT NULL)");

        db.execSQL("CREATE INDEX idx_logs_domain ON " + TABLE_LOGS + "(domain)");

        db.execSQL("CREATE TABLE " + TABLE_RULES + " ("
                + "domain TEXT PRIMARY KEY,"
                + "rule_type INTEGER NOT NULL,"
                + "created_at INTEGER NOT NULL)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        db.execSQL("DROP TABLE IF EXISTS " + TABLE_DAILY);
        db.execSQL("DROP TABLE IF EXISTS " + TABLE_LOGS);
        db.execSQL("DROP TABLE IF EXISTS " + TABLE_RULES);
        onCreate(db);
    }

    public static String getTodayKey() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Calendar.getInstance().getTime());
    }

    public synchronized void recordQuery(String domain, boolean blocked) {
        SQLiteDatabase db = getWritableDatabase();
        String today = getTodayKey();
        db.execSQL("INSERT OR IGNORE INTO " + TABLE_DAILY
                + " (date, blocked_count, allowed_count) VALUES (?, 0, 0)", new Object[]{today});

        if (blocked) {
            db.execSQL("UPDATE " + TABLE_DAILY
                    + " SET blocked_count = blocked_count + 1 WHERE date = ?", new Object[]{today});

            ContentValues cv = new ContentValues();
            cv.put("domain", domain);
            cv.put("timestamp", System.currentTimeMillis());
            db.insert(TABLE_LOGS, null, cv);

            db.execSQL("DELETE FROM " + TABLE_LOGS + " WHERE id <= "
                    + "(SELECT id FROM " + TABLE_LOGS + " ORDER BY id DESC LIMIT 1 OFFSET 10000)");
        } else {
            db.execSQL("UPDATE " + TABLE_DAILY
                    + " SET allowed_count = allowed_count + 1 WHERE date = ?", new Object[]{today});
        }
    }

    public int[] getTodayCounts() {
        SQLiteDatabase db = getReadableDatabase();
        int[] res = new int[]{0, 0};
        try (Cursor c = db.rawQuery("SELECT blocked_count, allowed_count FROM " + TABLE_DAILY
                + " WHERE date = ?", new String[]{getTodayKey()})) {
            if (c.moveToFirst()) {
                res[0] = c.getInt(0);
                res[1] = c.getInt(1);
            }
        }
        return res;
    }

    public int[] getTotalCounts() {
        SQLiteDatabase db = getReadableDatabase();
        int[] res = new int[]{0, 0};
        try (Cursor c = db.rawQuery("SELECT COALESCE(SUM(blocked_count),0), "
                + "COALESCE(SUM(allowed_count),0) FROM " + TABLE_DAILY, null)) {
            if (c.moveToFirst()) {
                res[0] = c.getInt(0);
                res[1] = c.getInt(1);
            }
        }
        return res;
    }

    public List<DayStat> getLast7DaysStats() {
        Map<String, int[]> map = new HashMap<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery("SELECT date, blocked_count, allowed_count FROM " + TABLE_DAILY
                + " ORDER BY date DESC LIMIT 7", null)) {
            while (c.moveToNext()) {
                map.put(c.getString(0), new int[]{c.getInt(1), c.getInt(2)});
            }
        }

        SimpleDateFormat keyFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        SimpleDateFormat labelFmt = new SimpleDateFormat("EEE", new Locale("ar"));

        List<DayStat> result = new ArrayList<>(7);
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DAY_OF_YEAR, -6);

        for (int i = 0; i < 7; i++) {
            String key = keyFmt.format(cal.getTime());
            String label = labelFmt.format(cal.getTime());
            int[] counts = map.get(key);
            result.add(new DayStat(key, label,
                    counts != null ? counts[0] : 0,
                    counts != null ? counts[1] : 0));
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        return result;
    }

    public List<DomainCount> getTopBlockedDomains(int limit) {
        List<DomainCount> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery("SELECT domain, COUNT(*) AS cnt FROM " + TABLE_LOGS
                + " GROUP BY domain ORDER BY cnt DESC LIMIT ?", new String[]{String.valueOf(limit)})) {
            while (c.moveToNext()) {
                list.add(new DomainCount(c.getString(0), c.getInt(1)));
            }
        }
        return list;
    }

    public synchronized void clearAllStats() {
        SQLiteDatabase db = getWritableDatabase();
        db.delete(TABLE_DAILY, null, null);
        db.delete(TABLE_LOGS, null, null);
    }

    public synchronized void addUserRule(String domain, int ruleType) {
        String normalized = HostsLoader.normalizeDomain(domain);
        if (normalized.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("domain", normalized);
        cv.put("rule_type", ruleType);
        cv.put("created_at", System.currentTimeMillis());
        db.insertWithOnConflict(TABLE_RULES, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public synchronized void deleteUserRule(String domain) {
        SQLiteDatabase db = getWritableDatabase();
        db.delete(TABLE_RULES, "domain = ?", new String[]{HostsLoader.normalizeDomain(domain)});
    }

    public List<String> getUserRules(int ruleType) {
        List<String> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery("SELECT domain FROM " + TABLE_RULES
                + " WHERE rule_type = ? ORDER BY created_at DESC", new String[]{String.valueOf(ruleType)})) {
            while (c.moveToNext()) {
                list.add(c.getString(0));
            }
        }
        return list;
    }
}
