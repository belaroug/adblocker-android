package com.adblocker.app;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * تحميل وتحليل ملف hosts المدمج وتحديثه من الإنترنت مع التحقق من سلامة الملف.
 */
public class HostsLoader {

    private static final String TAG = "HostsLoader";
    private static final String ASSET_HOSTS = "hosts.txt";
    private static final String INTERNAL_HOSTS = "hosts.txt";
    private static final String TEMP_HOSTS = "hosts.txt.tmp";

    private static final long MAX_DOWNLOAD_BYTES = 25L * 1024L * 1024L;
    private static final int MIN_VALID_DOMAINS = 500;

    private static final Pattern DOMAIN_PATTERN = Pattern.compile(
            "^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$"
    );

    private final Context context;
    private final AppPreferences prefs;

    private volatile Set<String> blockedHosts = new HashSet<>();
    private volatile Set<String> userBlacklist = new HashSet<>();
    private volatile Set<String> userWhitelist = new HashSet<>();

    public static class UpdateResult {
        public final boolean success;
        public final int domainCount;
        public final String sha256Short;
        public final String message;

        public UpdateResult(boolean success, int domainCount, String sha256Short, String message) {
            this.success = success;
            this.domainCount = domainCount;
            this.sha256Short = sha256Short;
            this.message = message;
        }
    }

    public HostsLoader(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = new AppPreferences(this.context);
    }

    public File getHostsFile() {
        return new File(context.getFilesDir(), INTERNAL_HOSTS);
    }

    public void copyBundledHostsIfNeeded() {
        File target = getHostsFile();
        if (target.exists() && target.length() > 0) {
            return;
        }
        try (InputStream in = context.getAssets().open(ASSET_HOSTS);
             FileOutputStream out = new FileOutputStream(target)) {
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) != -1) {
                out.write(buf, 0, len);
            }
            out.flush();
            Log.i(TAG, "تم نسخ ملف hosts المدمج إلى التخزين الداخلي.");
        } catch (IOException e) {
            Log.e(TAG, "فشل نسخ hosts.txt من assets: " + e.getMessage());
        }
    }

    public void loadAll(StatsDbHelper dbHelper) {
        copyBundledHostsIfNeeded();
        loadHostsFile();
        reloadUserRules(dbHelper);
    }

    public void reloadUserRules(StatsDbHelper dbHelper) {
        Set<String> newWhite = new HashSet<>();
        Set<String> newBlack = new HashSet<>();
        for (String d : dbHelper.getUserRules(StatsDbHelper.RULE_WHITELIST)) {
            newWhite.add(normalizeDomain(d));
        }
        for (String d : dbHelper.getUserRules(StatsDbHelper.RULE_BLACKLIST)) {
            newBlack.add(normalizeDomain(d));
        }
        this.userWhitelist = newWhite;
        this.userBlacklist = newBlack;
    }

    private void loadHostsFile() {
        File file = getHostsFile();
        Set<String> newSet = new HashSet<>(16384);
        if (!file.exists()) {
            this.blockedHosts = newSet;
            return;
        }

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8), 16384)) {
            String line;
            while ((line = reader.readLine()) != null) {
                String domain = extractDomain(line);
                if (domain != null) {
                    newSet.add(domain);
                }
            }
            this.blockedHosts = newSet;
            Log.i(TAG, "تم تحميل " + newSet.size() + " نطاق إعلانات.");
        } catch (IOException e) {
            Log.e(TAG, "خطأ أثناء قراءة ملف hosts: " + e.getMessage());
        }
    }

    public int getBlockedDomainCount() {
        return blockedHosts.size();
    }

    public boolean isBlocked(String rawDomain) {
        String domain = normalizeDomain(rawDomain);
        if (domain.isEmpty()) return false;

        if (matchesSetOrParent(domain, userWhitelist)) {
            return false;
        }
        if (matchesSetOrParent(domain, userBlacklist)) {
            return true;
        }
        return matchesSetOrParent(domain, blockedHosts);
    }

    private boolean matchesSetOrParent(String domain, Set<String> set) {
        if (set.isEmpty()) return false;
        if (set.contains(domain)) return true;

        int dot = domain.indexOf('.');
        while (dot != -1) {
            String parent = domain.substring(dot + 1);
            if (parent.indexOf('.') == -1) break;
            if (set.contains(parent)) return true;
            dot = domain.indexOf('.', dot + 1);
        }
        return false;
    }

    public UpdateResult updateFromUrl(String urlString) {
        File tempFile = new File(context.getFilesDir(), TEMP_HOSTS);
        File targetFile = getHostsFile();
        HttpURLConnection conn = null;

        try {
            URL url = new URL(urlString);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                return new UpdateResult(false, 0, "", "يُسمح فقط بروابط HTTPS الآمنة");
            }

            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(30_000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "AdBlockerAndroid/1.0");

            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                return new UpdateResult(false, 0, "", "فشل التنزيل: رمز الاستجابة HTTP " + code);
            }

            long contentLength = conn.getContentLengthLong();
            if (contentLength > MAX_DOWNLOAD_BYTES) {
                return new UpdateResult(false, 0, "", "حجم الملف يتجاوز الحد المسموح (25MB)");
            }

            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            int validCount = 0;
            long totalBytes = 0;
            Set<String> newSet = new HashSet<>(32768);

            try (DigestInputStream din = new DigestInputStream(conn.getInputStream(), sha256);
                 BufferedReader reader = new BufferedReader(
                         new InputStreamReader(din, StandardCharsets.UTF_8), 16384);
                 BufferedWriter writer = new BufferedWriter(
                         new OutputStreamWriter(new FileOutputStream(tempFile), StandardCharsets.UTF_8), 16384)) {

                String line;
                while ((line = reader.readLine()) != null) {
                    totalBytes += line.length() + 1;
                    if (totalBytes > MAX_DOWNLOAD_BYTES) {
                        tempFile.delete();
                        return new UpdateResult(false, 0, "", "تم إيقاف التنزيل: حجم البيانات أكبر من المسموح");
                    }
                    String domain = extractDomain(line);
                    if (domain != null && newSet.add(domain)) {
                        writer.write("0.0.0.0 ");
                        writer.write(domain);
                        writer.newLine();
                        validCount++;
                    }
                }
                writer.flush();
            }

            if (validCount < MIN_VALID_DOMAINS) {
                tempFile.delete();
                return new UpdateResult(false, validCount, "",
                        "الملف غير صالح أو يحتوي عدد نطاقات قليل جداً (" + validCount + ")");
            }

            if (targetFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                targetFile.delete();
            }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.delete();
                return new UpdateResult(false, 0, "", "تعذر حفظ الملف المحدّث على التخزين الداخلي");
            }

            this.blockedHosts = newSet;
            prefs.setLastUpdateInfo(System.currentTimeMillis(), validCount);

            String hashHex = bytesToHex(sha256.digest()).substring(0, 12);
            return new UpdateResult(true, validCount, hashHex,
                    "تم التحديث بنجاح (" + validCount + " نطاق)");
        } catch (Exception e) {
            if (tempFile.exists()) tempFile.delete();
            return new UpdateResult(false, 0, "", "خطأ أثناء التحديث: " + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static String extractDomain(String rawLine) {
        if (rawLine == null) return null;
        String line = rawLine.trim();
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("!") || line.startsWith("@@")) {
            return null;
        }

        int commentIdx = line.indexOf('#');
        if (commentIdx >= 0) {
            line = line.substring(0, commentIdx).trim();
        }
        if (line.isEmpty()) return null;

        String candidate;
        if (line.startsWith("||")) {
            int end = line.indexOf('^');
            if (end <= 2) return null;
            candidate = line.substring(2, end);
            if (candidate.contains("/") || candidate.contains("*")) return null;
        } else {
            String[] parts = line.split("\\s+");
            if (parts.length >= 2 && (parts[0].equals("0.0.0.0")
                    || parts[0].equals("127.0.0.1")
                    || parts[0].equals("::1")
                    || parts[0].equals("::"))) {
                candidate = parts[1];
            } else if (parts.length == 1) {
                candidate = parts[0];
            } else {
                return null;
            }
        }

        candidate = normalizeDomain(candidate);
        if (candidate.equals("localhost")
                || candidate.equals("localhost.localdomain")
                || candidate.equals("broadcasthost")
                || candidate.equals("ip6-localhost")
                || candidate.equals("local")) {
            return null;
        }
        return DOMAIN_PATTERN.matcher(candidate).matches() ? candidate : null;
    }

    public static String normalizeDomain(String domain) {
        if (domain == null) return "";
        String d = domain.trim().toLowerCase(Locale.ROOT);
        while (d.endsWith(".")) {
            d = d.substring(0, d.length() - 1);
        }
        return d;
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
