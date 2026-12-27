package com.adblocker.app;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.ProgressBar;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.switchmaterial.SwitchMaterial;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executors;

/**
 * شاشة الإعدادات.
 */
public class SettingsActivity extends AppCompatActivity {

    private AppPreferences prefs;
    private TextView tvLastUpdate;
    private ProgressBar progressUpdate;
    private MaterialButton btnUpdateHosts;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        prefs = new AppPreferences(this);

        MaterialToolbar toolbar = findViewById(R.id.toolbarSettings);
        toolbar.setNavigationOnClickListener(v -> finish());

        tvLastUpdate = findViewById(R.id.tvLastUpdate);
        progressUpdate = findViewById(R.id.progressUpdate);
        btnUpdateHosts = findViewById(R.id.btnUpdateHosts);

        setupBlocklistSource();
        setupDnsAndRouting();
        setupToggles();
        refreshLastUpdateLabel();

        btnUpdateHosts.setOnClickListener(v -> updateHostsNow());
    }

    private void setupBlocklistSource() {
        RadioGroup rg = findViewById(R.id.rgBlocklistSource);
        String url = prefs.getBlocklistUrl();
        if (AppPreferences.URL_ADGUARD_DNS.equals(url)) {
            rg.check(R.id.rbAdGuard);
        } else if (AppPreferences.URL_OISD_SMALL.equals(url)) {
            rg.check(R.id.rbEnergized);
        } else {
            rg.check(R.id.rbStevenBlack);
        }

        rg.setOnCheckedChangeListener((group, checkedId) -> {
            if (checkedId == R.id.rbAdGuard) {
                prefs.setBlocklistUrl(AppPreferences.URL_ADGUARD_DNS);
            } else if (checkedId == R.id.rbEnergized) {
                prefs.setBlocklistUrl(AppPreferences.URL_OISD_SMALL);
            } else {
                prefs.setBlocklistUrl(AppPreferences.URL_STEVEN_BLACK);
            }
        });
    }

    private void setupDnsAndRouting() {
        RadioGroup rgDns = findViewById(R.id.rgDnsServer);
        String dns = prefs.getUpstreamDns();
        if ("1.1.1.1".equals(dns)) {
            rgDns.check(R.id.rbDnsCloudflare);
        } else if ("9.9.9.9".equals(dns)) {
            rgDns.check(R.id.rbDnsQuad9);
        } else if (AppPreferences.DNS_SYSTEM.equals(dns)) {
            rgDns.check(R.id.rbDnsSystem);
        } else {
            rgDns.check(R.id.rbDnsGoogle);
        }

        rgDns.setOnCheckedChangeListener((group, checkedId) -> {
            if (checkedId == R.id.rbDnsCloudflare) {
                prefs.setUpstreamDns("1.1.1.1");
            } else if (checkedId == R.id.rbDnsQuad9) {
                prefs.setUpstreamDns("9.9.9.9");
            } else if (checkedId == R.id.rbDnsSystem) {
                prefs.setUpstreamDns(AppPreferences.DNS_SYSTEM);
            } else {
                prefs.setUpstreamDns("8.8.8.8");
            }
        });

        SwitchMaterial switchFullRoute = findViewById(R.id.switchFullRoute);
        switchFullRoute.setChecked(prefs.isFullRouteMode());
        switchFullRoute.setOnCheckedChangeListener((btn, checked) -> {
            prefs.setFullRouteMode(checked);
            if (AdBlockVpnService.isRunning()) {
                Intent i = new Intent(this, AdBlockVpnService.class);
                i.setAction(AdBlockVpnService.ACTION_RESTART);
                ContextCompat.startForegroundService(this, i);
            }
        });
    }

    private void setupToggles() {
        SwitchMaterial swAutoUpdate = findViewById(R.id.switchAutoUpdate);
        swAutoUpdate.setChecked(prefs.isAutoUpdateEnabled());
        swAutoUpdate.setOnCheckedChangeListener((btn, checked) -> prefs.setAutoUpdateEnabled(checked));

        SwitchMaterial swAutoStart = findViewById(R.id.switchAutoStart);
        swAutoStart.setChecked(prefs.isAutoStartEnabled());
        swAutoStart.setOnCheckedChangeListener((btn, checked) -> prefs.setAutoStartEnabled(checked));
    }

    private void refreshLastUpdateLabel() {
        long time = prefs.getLastUpdateTimeMs();
        int count = prefs.getLastUpdateCount();
        if (time <= 0L) {
            tvLastUpdate.setText("آخر تحديث: القائمة المدمجة (اضغط للتحديث من الإنترنت)");
        } else {
            String formatted = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(time));
            tvLastUpdate.setText(String.format(Locale.US, "آخر تحديث: %s (%,d نطاق)", formatted, count));
        }
    }

    private void updateHostsNow() {
        btnUpdateHosts.setEnabled(false);
        progressUpdate.setVisibility(View.VISIBLE);
        tvLastUpdate.setText("جارٍ التنزيل والتحقق من سلامة القائمة...");

        String targetUrl = prefs.getBlocklistUrl();
        Executors.newSingleThreadExecutor().execute(() -> {
            HostsLoader loader = new HostsLoader(this);
            HostsLoader.UpdateResult result = loader.updateFromUrl(targetUrl);

            runOnUiThread(() -> {
                btnUpdateHosts.setEnabled(true);
                progressUpdate.setVisibility(View.GONE);
                if (result.success) {
                    refreshLastUpdateLabel();
                    Toast.makeText(this,
                            result.message + "\nSHA-256: " + result.sha256Short,
                            Toast.LENGTH_LONG).show();
                    if (AdBlockVpnService.isRunning()) {
                        Intent i = new Intent(this, AdBlockVpnService.class);
                        i.setAction(AdBlockVpnService.ACTION_RESTART);
                        ContextCompat.startForegroundService(this, i);
                    }
                } else {
                    refreshLastUpdateLabel();
                    Toast.makeText(this, result.message, Toast.LENGTH_LONG).show();
                }
            });
        });
    }
}
