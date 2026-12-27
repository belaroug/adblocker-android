package com.adblocker.app;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.switchmaterial.SwitchMaterial;

import java.util.Locale;
import java.util.concurrent.Executors;

/**
 * الشاشة الرئيسية لتطبيق حاجب الإعلانات.
 */
public class MainActivity extends AppCompatActivity {

    private SwitchMaterial switchVpn;
    private FrameLayout btnShieldCircle;
    private ImageView ivShieldStatus;
    private TextView tvStatus, tvStatusSub, tvBlocklistInfo;
    private TextView tvBlockedToday, tvTotalToday, tvBlockRate;
    private ProgressBar progressBlockRate;

    private StatsDbHelper dbHelper;
    private AppPreferences prefs;
    private boolean updatingSwitchInternally = false;

    private final ActivityResultLauncher<Intent> vpnPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == Activity.RESULT_OK) {
                    startVpnService();
                } else {
                    setSwitchState(false);
                    Toast.makeText(this, "يجب منح إذن VPN لتفعيل الحماية", Toast.LENGTH_LONG).show();
                }
            });

    private final ActivityResultLauncher<String> notificationPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted ->
                    requestVpnAndStart());

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            boolean running = intent.getBooleanExtra(AdBlockVpnService.EXTRA_RUNNING, false);
            int blocked = intent.getIntExtra(AdBlockVpnService.EXTRA_BLOCKED_TODAY, 0);
            int total = intent.getIntExtra(AdBlockVpnService.EXTRA_TOTAL_TODAY, 0);
            updateUiState(running, blocked, total);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        dbHelper = StatsDbHelper.getInstance(this);
        prefs = new AppPreferences(this);

        bindViews();
        setupListeners();
        preloadBundledHostsInfo();
    }

    private void bindViews() {
        switchVpn = findViewById(R.id.switchVpn);
        btnShieldCircle = findViewById(R.id.btnShieldCircle);
        ivShieldStatus = findViewById(R.id.ivShieldStatus);
        tvStatus = findViewById(R.id.tvStatus);
        tvStatusSub = findViewById(R.id.tvStatusSub);
        tvBlocklistInfo = findViewById(R.id.tvBlocklistInfo);
        tvBlockedToday = findViewById(R.id.tvBlockedToday);
        tvTotalToday = findViewById(R.id.tvTotalToday);
        tvBlockRate = findViewById(R.id.tvBlockRate);
        progressBlockRate = findViewById(R.id.progressBlockRate);
    }

    private void setupListeners() {
        switchVpn.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (updatingSwitchInternally) return;
            if (isChecked) {
                ensureNotificationThenStart();
            } else {
                stopVpnService();
            }
        });

        btnShieldCircle.setOnClickListener(v -> switchVpn.toggle());

        findViewById(R.id.cardStats).setOnClickListener(v ->
                startActivity(new Intent(this, StatsActivity.class)));

        findViewById(R.id.cardBlocklist).setOnClickListener(v ->
                startActivity(new Intent(this, BlocklistActivity.class)));

        findViewById(R.id.cardSettings).setOnClickListener(v ->
                startActivity(new Intent(this, SettingsActivity.class)));
    }

    private void preloadBundledHostsInfo() {
        Executors.newSingleThreadExecutor().execute(() -> {
            HostsLoader loader = new HostsLoader(this);
            loader.copyBundledHostsIfNeeded();
            int count = prefs.getLastUpdateCount();
            if (count == 0) {
                loader.loadAll(dbHelper);
                count = loader.getBlockedDomainCount();
            }
            int finalCount = count;
            runOnUiThread(() -> tvBlocklistInfo.setText(
                    String.format(Locale.US, "قائمة الحجب: %,d نطاق محلياً", finalCount)));
        });
    }

    private void ensureNotificationThenStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
        } else {
            requestVpnAndStart();
        }
    }

    private void requestVpnAndStart() {
        Intent prepareIntent = VpnService.prepare(this);
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent);
        } else {
            startVpnService();
        }
    }

    private void startVpnService() {
        Intent intent = new Intent(this, AdBlockVpnService.class);
        intent.setAction(AdBlockVpnService.ACTION_START);
        ContextCompat.startForegroundService(this, intent);
        tvStatus.setText(R.string.status_connecting);
    }

    private void stopVpnService() {
        Intent intent = new Intent(this, AdBlockVpnService.class);
        intent.setAction(AdBlockVpnService.ACTION_STOP);
        startService(intent);
        int[] today = dbHelper.getTodayCounts();
        updateUiState(false, today[0], today[0] + today[1]);
    }

    private void setSwitchState(boolean checked) {
        updatingSwitchInternally = true;
        switchVpn.setChecked(checked);
        updatingSwitchInternally = false;
    }

    private void updateUiState(boolean running, int blocked, int total) {
        setSwitchState(running);

        int mainColor = ContextCompat.getColor(this, running ? R.color.vpn_active : R.color.vpn_inactive);
        int softColor = ContextCompat.getColor(this, running ? R.color.vpn_active_soft : R.color.vpn_inactive_soft);

        tvStatus.setText(running ? R.string.status_on : R.string.status_off);
        tvStatus.setTextColor(mainColor);
        tvStatusSub.setText(running
                ? "يعمل عبر VPN محلي آمن بدون سيرفر خارجي"
                : "اضغط لتفعيل VPN المحلي بدون روت");

        ivShieldStatus.setImageTintList(ColorStateList.valueOf(mainColor));
        if (btnShieldCircle.getBackground() instanceof GradientDrawable) {
            GradientDrawable ring = (GradientDrawable) btnShieldCircle.getBackground().mutate();
            ring.setColor(softColor);
            ring.setStroke(dpToPx(4), mainColor);
        }

        tvBlockedToday.setText(String.format(Locale.US, "%,d", blocked));
        tvTotalToday.setText(String.format(Locale.US, "%,d", total));

        int percent = total > 0 ? Math.min(100, Math.round((blocked * 100f) / total)) : 0;
        tvBlockRate.setText(percent + "%");
        progressBlockRate.setProgress(percent);
    }

    private int dpToPx(int dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter filter = new IntentFilter(AdBlockVpnService.BROADCAST_STATE);
        ContextCompat.registerReceiver(this, stateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);

        int[] today = dbHelper.getTodayCounts();
        updateUiState(AdBlockVpnService.isRunning(), today[0], today[0] + today[1]);
        preloadBundledHostsInfo();
    }

    @Override
    protected void onPause() {
        try {
            unregisterReceiver(stateReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        super.onPause();
    }
}
