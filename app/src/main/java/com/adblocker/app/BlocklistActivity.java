package com.adblocker.app;

import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.floatingactionbutton.FloatingActionButton;
import com.google.android.material.switchmaterial.SwitchMaterial;
import com.google.android.material.tabs.TabLayout;
import com.google.android.material.textfield.TextInputEditText;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;

/**
 * شاشة إدارة القوائم السوداء والبيضاء والتطبيقات المستثناة.
 */
public class BlocklistActivity extends AppCompatActivity {

    private static final int TAB_BLACKLIST = 0;
    private static final int TAB_WHITELIST = 1;
    private static final int TAB_APPS = 2;

    private StatsDbHelper dbHelper;
    private AppPreferences prefs;

    private RecyclerView rvList;
    private ProgressBar progressBar;
    private TextView tvEmpty;
    private FloatingActionButton fabAdd;
    private TextInputEditText etSearch;

    private int currentTab = TAB_BLACKLIST;
    private List<String> allDomains = new ArrayList<>();
    private List<AppEntry> allApps = new ArrayList<>();
    private Set<String> excludedApps;

    private final DomainAdapter domainAdapter = new DomainAdapter();
    private final AppAdapter appAdapter = new AppAdapter();

    private static class AppEntry {
        final String name;
        final String pkg;
        final Drawable icon;

        AppEntry(String name, String pkg, Drawable icon) {
            this.name = name;
            this.pkg = pkg;
            this.icon = icon;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_blocklist);

        dbHelper = StatsDbHelper.getInstance(this);
        prefs = new AppPreferences(this);
        excludedApps = prefs.getExcludedApps();

        MaterialToolbar toolbar = findViewById(R.id.toolbarBlocklist);
        toolbar.setNavigationOnClickListener(v -> finish());

        rvList = findViewById(R.id.rvBlocklist);
        rvList.setLayoutManager(new LinearLayoutManager(this));
        progressBar = findViewById(R.id.progressBlocklist);
        tvEmpty = findViewById(R.id.tvEmptyList);
        fabAdd = findViewById(R.id.fabAddDomain);
        etSearch = findViewById(R.id.etSearch);

        TabLayout tabLayout = findViewById(R.id.tabLayout);
        tabLayout.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
            @Override
            public void onTabSelected(TabLayout.Tab tab) {
                currentTab = tab.getPosition();
                etSearch.setText("");
                switchTab();
            }

            @Override
            public void onTabUnselected(TabLayout.Tab tab) {
            }

            @Override
            public void onTabReselected(TabLayout.Tab tab) {
            }
        });

        etSearch.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                applyFilter(s.toString());
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });

        fabAdd.setOnClickListener(v -> showAddDomainDialog());

        switchTab();
    }

    private void switchTab() {
        if (currentTab == TAB_APPS) {
            fabAdd.hide();
            rvList.setAdapter(appAdapter);
            loadAppsAsync();
        } else {
            fabAdd.show();
            rvList.setAdapter(domainAdapter);
            loadDomains();
        }
    }

    private void loadDomains() {
        int type = (currentTab == TAB_BLACKLIST)
                ? StatsDbHelper.RULE_BLACKLIST : StatsDbHelper.RULE_WHITELIST;
        allDomains = dbHelper.getUserRules(type);
        applyFilter(etSearch.getText() != null ? etSearch.getText().toString() : "");
    }

    private void loadAppsAsync() {
        if (!allApps.isEmpty()) {
            applyFilter(etSearch.getText() != null ? etSearch.getText().toString() : "");
            return;
        }
        progressBar.setVisibility(View.VISIBLE);
        tvEmpty.setVisibility(View.GONE);

        Executors.newSingleThreadExecutor().execute(() -> {
            PackageManager pm = getPackageManager();
            List<ApplicationInfo> installed = pm.getInstalledApplications(0);
            List<AppEntry> result = new ArrayList<>();
            String myPkg = getPackageName();

            for (ApplicationInfo ai : installed) {
                if (ai.packageName.equals(myPkg)) continue;
                if (pm.getLaunchIntentForPackage(ai.packageName) == null) continue;
                String label = pm.getApplicationLabel(ai).toString();
                Drawable icon = pm.getApplicationIcon(ai);
                result.add(new AppEntry(label, ai.packageName, icon));
            }

            Collections.sort(result, (a, b) -> a.name.compareToIgnoreCase(b.name));
            allApps = result;

            runOnUiThread(() -> {
                progressBar.setVisibility(View.GONE);
                applyFilter(etSearch.getText() != null ? etSearch.getText().toString() : "");
            });
        });
    }

    private void applyFilter(String query) {
        String q = query.trim().toLowerCase(Locale.ROOT);
        if (currentTab == TAB_APPS) {
            List<AppEntry> filtered = new ArrayList<>();
            for (AppEntry app : allApps) {
                if (q.isEmpty() || app.name.toLowerCase(Locale.ROOT).contains(q)
                        || app.pkg.toLowerCase(Locale.ROOT).contains(q)) {
                    filtered.add(app);
                }
            }
            appAdapter.setItems(filtered);
            tvEmpty.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
        } else {
            List<String> filtered = new ArrayList<>();
            for (String d : allDomains) {
                if (q.isEmpty() || d.contains(q)) {
                    filtered.add(d);
                }
            }
            domainAdapter.setItems(filtered);
            tvEmpty.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
        }
    }

    private void showAddDomainDialog() {
        final boolean isBlacklist = (currentTab == TAB_BLACKLIST);
        final TextInputEditText input = new TextInputEditText(this);
        input.setHint("ads.example.com");
        input.setTextDirection(View.TEXT_DIRECTION_LTR);
        input.setPadding(48, 32, 48, 32);

        new MaterialAlertDialogBuilder(this)
                .setTitle(isBlacklist ? "إضافة نطاق للقائمة السوداء" : "إضافة نطاق للقائمة البيضاء")
                .setView(input)
                .setPositiveButton("إضافة", (dialog, which) -> {
                    String raw = input.getText() != null ? input.getText().toString() : "";
                    String normalized = HostsLoader.extractDomain(raw);
                    if (normalized == null) {
                        Toast.makeText(this, "صيغة النطاق غير صحيحة", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    int ruleType = isBlacklist
                            ? StatsDbHelper.RULE_BLACKLIST : StatsDbHelper.RULE_WHITELIST;
                    dbHelper.addUserRule(normalized, ruleType);
                    loadDomains();
                    notifyServiceReloadRules();
                    Toast.makeText(this, "تمت إضافة: " + normalized, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private void notifyServiceReloadRules() {
        if (AdBlockVpnService.isRunning()) {
            Intent i = new Intent(this, AdBlockVpnService.class);
            i.setAction(AdBlockVpnService.ACTION_RELOAD_RULES);
            ContextCompat.startForegroundService(this, i);
        }
    }

    private void notifyServiceRestartIfNeeded() {
        if (AdBlockVpnService.isRunning()) {
            Intent i = new Intent(this, AdBlockVpnService.class);
            i.setAction(AdBlockVpnService.ACTION_RESTART);
            ContextCompat.startForegroundService(this, i);
        }
    }

    private class DomainAdapter extends RecyclerView.Adapter<DomainAdapter.VH> {
        private List<String> items = new ArrayList<>();

        void setItems(List<String> list) {
            this.items = list;
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_domain, parent, false);
            return new VH(v);
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int pos) {
            String domain = items.get(pos);
            h.tvDomain.setText(domain);
            h.btnDelete.setOnClickListener(v -> {
                dbHelper.deleteUserRule(domain);
                loadDomains();
                notifyServiceReloadRules();
            });
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        class VH extends RecyclerView.ViewHolder {
            final TextView tvDomain;
            final ImageButton btnDelete;

            VH(View v) {
                super(v);
                tvDomain = v.findViewById(R.id.tvDomainName);
                btnDelete = v.findViewById(R.id.btnDeleteDomain);
            }
        }
    }

    private class AppAdapter extends RecyclerView.Adapter<AppAdapter.VH> {
        private List<AppEntry> items = new ArrayList<>();

        void setItems(List<AppEntry> list) {
            this.items = list;
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_app, parent, false);
            return new VH(v);
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int pos) {
            AppEntry app = items.get(pos);
            h.tvName.setText(app.name);
            h.tvPkg.setText(app.pkg);
            h.ivIcon.setImageDrawable(app.icon);

            h.swExclude.setOnCheckedChangeListener(null);
            h.swExclude.setChecked(excludedApps.contains(app.pkg));
            h.swExclude.setOnCheckedChangeListener((btn, checked) -> {
                if (checked) {
                    excludedApps.add(app.pkg);
                } else {
                    excludedApps.remove(app.pkg);
                }
                prefs.setExcludedApps(excludedApps);
                notifyServiceRestartIfNeeded();
            });
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        class VH extends RecyclerView.ViewHolder {
            final ImageView ivIcon;
            final TextView tvName, tvPkg;
            final SwitchMaterial swExclude;

            VH(View v) {
                super(v);
                ivIcon = v.findViewById(R.id.ivAppIcon);
                tvName = v.findViewById(R.id.tvAppName);
                tvPkg = v.findViewById(R.id.tvPackageName);
                swExclude = v.findViewById(R.id.switchExcludeApp);
            }
        }
    }
}
