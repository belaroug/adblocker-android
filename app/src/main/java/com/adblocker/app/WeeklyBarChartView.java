package com.adblocker.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;

/**
 * مكوّن رسم بياني عمودي مخصص بـ Canvas لعرض الطلبات المحظورة آخر 7 أيام.
 */
public class WeeklyBarChartView extends View {

    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint valuePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private List<StatsDbHelper.DayStat> data = new ArrayList<>();

    public WeeklyBarChartView(Context context) {
        super(context);
        init(context);
    }

    public WeeklyBarChartView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    private void init(Context context) {
        float dp = context.getResources().getDisplayMetrics().density;

        barPaint.setColor(ContextCompat.getColor(context, R.color.chart_bar));
        barPaint.setStyle(Paint.Style.FILL);

        gridPaint.setColor(ContextCompat.getColor(context, R.color.chart_grid));
        gridPaint.setStrokeWidth(1f * dp);

        labelPaint.setColor(ContextCompat.getColor(context, R.color.text_secondary));
        labelPaint.setTextSize(11f * dp);
        labelPaint.setTextAlign(Paint.Align.CENTER);

        valuePaint.setColor(ContextCompat.getColor(context, R.color.text_primary));
        valuePaint.setTextSize(10f * dp);
        valuePaint.setTextAlign(Paint.Align.CENTER);
        valuePaint.setFakeBoldText(true);
    }

    public void setData(List<StatsDbHelper.DayStat> stats) {
        this.data = stats != null ? stats : new ArrayList<>();
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (data.isEmpty()) return;

        float dp = getResources().getDisplayMetrics().density;
        float topPad = 24f * dp;
        float bottomPad = 32f * dp;
        float sidePad = 8f * dp;

        float chartW = getWidth() - (sidePad * 2);
        float chartH = getHeight() - topPad - bottomPad;
        if (chartW <= 0 || chartH <= 0) return;

        int maxVal = 1;
        for (StatsDbHelper.DayStat d : data) {
            if (d.blocked > maxVal) maxVal = d.blocked;
        }

        for (int i = 0; i <= 3; i++) {
            float y = topPad + (chartH * i / 3f);
            canvas.drawLine(sidePad, y, getWidth() - sidePad, y, gridPaint);
        }

        int count = data.size();
        float slotW = chartW / count;
        float barW = slotW * 0.52f;
        float corner = 6f * dp;

        for (int i = 0; i < count; i++) {
            StatsDbHelper.DayStat item = data.get(i);
            float centerX = sidePad + slotW * i + slotW / 2f;
            float ratio = (float) item.blocked / maxVal;
            float barH = Math.max(item.blocked > 0 ? 4f * dp : 0f, chartH * ratio);

            float left = centerX - barW / 2f;
            float right = centerX + barW / 2f;
            float bottom = topPad + chartH;
            float top = bottom - barH;

            rect.set(left, top, right, bottom);
            canvas.drawRoundRect(rect, corner, corner, barPaint);

            if (item.blocked > 0) {
                canvas.drawText(String.valueOf(item.blocked), centerX, top - 6f * dp, valuePaint);
            }
            canvas.drawText(item.dayLabel, centerX, getHeight() - 10f * dp, labelPaint);
        }
    }
}
