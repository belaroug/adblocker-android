package com.adblocker.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.util.Log;

import androidx.core.content.ContextCompat;

/**
 * يستقبل حدث إقلاع الهاتف (BOOT_COMPLETED) أو تحديث التطبيق،
 * ويعيد تشغيل خدمة VPN تلقائياً إذا فعّل المستخدم الخيار ومنح الإذن مسبقاً.
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }

        AppPreferences prefs = new AppPreferences(context);
        if (!prefs.isAutoStartEnabled()) return;

        if (VpnService.prepare(context) != null) {
            Log.w(TAG, "إذن VPN غير ممنوح بعد، تم تجاهل التشغيل التلقائي.");
            return;
        }

        try {
            Intent serviceIntent = new Intent(context, AdBlockVpnService.class);
            serviceIntent.setAction(AdBlockVpnService.ACTION_START);
            ContextCompat.startForegroundService(context, serviceIntent);
            Log.i(TAG, "تم بدء خدمة حاجب الإعلانات تلقائياً بعد الإقلاع.");
        } catch (Exception e) {
            Log.e(TAG, "تعذر تشغيل الخدمة تلقائياً: " + e.getMessage());
        }
    }
}
