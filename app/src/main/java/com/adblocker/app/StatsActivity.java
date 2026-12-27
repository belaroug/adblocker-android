package com.adblocker.app;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;

/**
 * شاشة الإحصائيات: تعرض الرسم البياني لآخر 7 أيام وأكثر النطاقات المحظورة.
 */
public class StatsActivity extends AppCompatActivity {

    private StatsDbHelper dbHelper;
    private WeeklyBarChartView chartView;
    private TextView tvTotalBlocked, tvTotalQueries, tvEmptyStats;
    private TopDomainAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_stats);

        dbHelper = StatsDbHelper.getInstance(this);

        MaterialToolbar toolbar = findViewById(R.id.toolbarStats);
        toolbar.setNavigationOnClickListener(v -> finish());

        chartView = findViewById(R.id.weeklyChart);
        tvTotalBlocked = findViewById(R.id.tvStatsTotalBlocked);
        tvTotalQueries = findViewById(R.id.tvStatsTotalQueries);
        tvEmptyStats = findViewById(R.id.tvEmptyStats);

        RecyclerView rv = findViewById(R.id.rvTopDomains);
        rv.setLayoutManager(new LinearLayoutManager(this));
        adapter = new TopDomainAdapter();
        rv.setAdapter(adapter);

        findViewById(R.id.btnResetStats).setOnClickListener(v -> confirmReset());

        loadStats();
    }

    private void loadStats() {
        Executors.newSingleThreadExecutor().execute(() -> {
            int[] totals = dbHelper.getTotalCounts();
            List<StatsDbHelper.DayStat> week = dbHelper.getLast7DaysStats();
            List<StatsDbHelper.DomainCount> top = dbHelper.getTopBlockedDomains(20);

            runOnUiThread(() -> {
                tvTotalBlocked.setText(String.format(Locale.US, "%,d", totals[0]));
                tvTotalQueries.setText(String.format(Locale.US, "%,d", totals[0] + totals[1]));
                chartView.setData(week);
                adapter.setItems(top);
                tvEmptyStats.setVisibility(top.isEmpty() ? View.VISIBLE : View.GONE);
            });
        });
    }

    private void confirmReset() {
        new MaterialAlertDialogBuilder(this)
                .setTitle("مسح الإحصائيات")
                .setMessage("هل أنت متأكد من مسح جميع سجلات الحجب والرسوم البيانية؟")
                .setPositiveButton("مسح", (d, w) -> {
                    dbHelper.clearAllStats();
                    loadStats();
                    Toast.makeText(this, "تم مسح الإحصائيات", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private static class TopDomainAdapter extends RecyclerView.Adapter<TopDomainAdapter.VH> {
        private List<StatsDbHelper.DomainCount> items = new ArrayList<>();

        void setItems(List<StatsDbHelper.DomainCount> list) {
            this.items = list != null ? list : new ArrayList<>();
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_top_domain, parent, false);
            return new VH(v);
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int pos) {
            StatsDbHelper.DomainCount dc = items.get(pos);
            h.tvDomain.setText(dc.domain);
            h.tvCount.setText(String.valueOf(dc.count));
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        static class VH extends RecyclerView.ViewHolder {
            final TextView tvDomain, tvCount;

            VH(View v) {
                super(v);
                tvDomain = v.findViewById(R.id.tvTopDomain);
                tvCount = v.findViewById(R.id.tvTopCount);
            }
        }
    }
}
