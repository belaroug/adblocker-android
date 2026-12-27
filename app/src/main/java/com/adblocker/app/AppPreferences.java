package com.adblocker.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.Set;

/**
 * مدير مركزي لإعدادات التطبيق عبر SharedPreferences.
 */
public class AppPreferences {

    private static final String PREF_NAME = "adblocker_prefs";

    private static final String KEY_AUTO_START = "auto_start_on_boot";
    private static final String KEY_AUTO_UPDATE = "auto_update_hosts";
    private static final String KEY_FULL_ROUTE = "full_route_mode";
    private static final String KEY_BLOCKLIST_URL = "blocklist_url";
    private static final String KEY_DNS_SERVER = "upstream_dns";
    private static final String KEY_LAST_UPDATE_MS = "last_hosts_update_ms";
    private static final String KEY_LAST_UPDATE_COUNT = "last_hosts_count";
    private static final String KEY_EXCLUDED_APPS = "excluded_apps";
    private static final String KEY_WAS_RUNNING = "vpn_was_running";

    public static final String URL_STEVEN_BLACK =
            "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts";
    public static final String URL_ADGUARD_DNS =
            "https://adguardteam.github.io/AdGuardSDNSFilter/Filters/filter.txt";
    public static final String URL_OISD_SMALL =
            "https://small.oisd.nl/domainswild2";

    public static final String DNS_SYSTEM = "SYSTEM";

    private final SharedPreferences prefs;

    public AppPreferences(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public boolean isAutoStartEnabled() {
        return prefs.getBoolean(KEY_AUTO_START, false);
    }

    public void setAutoStartEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_AUTO_START, enabled).apply();
    }

    public boolean isAutoUpdateEnabled() {
        return prefs.getBoolean(KEY_AUTO_UPDATE, true);
    }

    public void setAutoUpdateEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_AUTO_UPDATE, enabled).apply();
    }

    public boolean isFullRouteMode() {
        return prefs.getBoolean(KEY_FULL_ROUTE, true);
    }

    public void setFullRouteMode(boolean enabled) {
        prefs.edit().putBoolean(KEY_FULL_ROUTE, enabled).apply();
    }

    public String getBlocklistUrl() {
        return prefs.getString(KEY_BLOCKLIST_URL, URL_STEVEN_BLACK);
    }

    public void setBlocklistUrl(String url) {
        prefs.edit().putString(KEY_BLOCKLIST_URL, url).apply();
    }

    public String getUpstreamDns() {
        return prefs.getString(KEY_DNS_SERVER, "8.8.8.8");
    }

    public void setUpstreamDns(String dns) {
        prefs.edit().putString(KEY_DNS_SERVER, dns).apply();
    }

    public long getLastUpdateTimeMs() {
        return prefs.getLong(KEY_LAST_UPDATE_MS, 0L);
    }

    public void setLastUpdateInfo(long timeMs, int count) {
        prefs.edit()
                .putLong(KEY_LAST_UPDATE_MS, timeMs)
                .putInt(KEY_LAST_UPDATE_COUNT, count)
                .apply();
    }

    public int getLastUpdateCount() {
        return prefs.getInt(KEY_LAST_UPDATE_COUNT, 0);
    }

    public Set<String> getExcludedApps() {
        return new HashSet<>(prefs.getStringSet(KEY_EXCLUDED_APPS, new HashSet<>()));
    }

    public void setExcludedApps(Set<String> packages) {
        prefs.edit().putStringSet(KEY_EXCLUDED_APPS, new HashSet<>(packages)).apply();
    }

    public boolean wasVpnRunning() {
        return prefs.getBoolean(KEY_WAS_RUNNING, false);
    }

    public void setVpnRunning(boolean running) {
        prefs.edit().putBoolean(KEY_WAS_RUNNING, running).apply();
    }
}
