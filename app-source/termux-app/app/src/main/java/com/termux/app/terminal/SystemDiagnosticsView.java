package com.termux.app.terminal;

import android.app.ActivityManager;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.TrafficStats;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.util.AttributeSet;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Small, read-only system telemetry panel for the terminal HUD.
 */
public final class SystemDiagnosticsView extends LinearLayout {

    private static final int HUD_CYAN = 0xFF00F0FF;
    private static final int HUD_TEXT = 0xFFE0F4FF;
    private static final int HUD_MUTED = 0xFF648BA6;
    private static final int SAMPLE_INTERVAL_MS = 2000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final MetricRow cpuRow;
    private final MetricRow memoryRow;
    private final MetricRow storageRow;
    private final TextView networkValue;
    private final SparklineView networkSparkline;
    private final ActivityManager.MemoryInfo memoryInfo = new ActivityManager.MemoryInfo();

    private long previousCpuTotal = -1;
    private long previousCpuIdle = -1;
    private long previousTxBytes = -1;
    private long previousRxBytes = -1;
    private long previousNetworkSampleTime;

    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            updateMetrics();
            handler.postDelayed(this, SAMPLE_INTERVAL_MS);
        }
    };

    public SystemDiagnosticsView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(dp(6), dp(3), dp(6), dp(3));
        setBackgroundColor(0xB3030810);

        TextView heading = new TextView(context);
        heading.setText("SYSTEM DIAGNOSTICS  /  LIVE");
        heading.setTextColor(HUD_MUTED);
        heading.setTextSize(7);
        heading.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        addView(heading, new LayoutParams(
            LayoutParams.MATCH_PARENT, dp(12)));

        cpuRow = new MetricRow(context, "CPU");
        memoryRow = new MetricRow(context, "RAM");
        storageRow = new MetricRow(context, "DISK");
        addView(cpuRow, new LayoutParams(LayoutParams.MATCH_PARENT, dp(14)));
        addView(memoryRow, new LayoutParams(LayoutParams.MATCH_PARENT, dp(14)));
        addView(storageRow, new LayoutParams(LayoutParams.MATCH_PARENT, dp(14)));

        LinearLayout networkRow = new LinearLayout(context);
        networkRow.setOrientation(HORIZONTAL);
        networkRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView networkLabel = new TextView(context);
        networkLabel.setText("NET");
        networkLabel.setTextColor(HUD_TEXT);
        networkLabel.setTextSize(7);
        networkLabel.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        networkRow.addView(networkLabel, new LayoutParams(dp(38), LayoutParams.MATCH_PARENT));

        networkValue = new TextView(context);
        networkValue.setText("--");
        networkValue.setTextColor(HUD_CYAN);
        networkValue.setTextSize(7);
        networkValue.setTypeface(android.graphics.Typeface.MONOSPACE);
        networkValue.setSingleLine(true);
        networkValue.setEllipsize(android.text.TextUtils.TruncateAt.END);
        networkRow.addView(networkValue, new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));

        networkSparkline = new SparklineView(context);
        LayoutParams sparklineParams = new LayoutParams(dp(56), dp(12));
        sparklineParams.setMargins(dp(4), 0, 0, 0);
        networkRow.addView(networkSparkline, sparklineParams);
        addView(networkRow, new LayoutParams(LayoutParams.MATCH_PARENT, dp(15)));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        handler.removeCallbacks(refreshRunnable);
        handler.post(refreshRunnable);
    }

    @Override
    protected void onDetachedFromWindow() {
        handler.removeCallbacks(refreshRunnable);
        super.onDetachedFromWindow();
    }

    private void updateMetrics() {
        int cpuPercent = readCpuPercent();
        cpuRow.setValue(cpuPercent < 0 ? "--" : cpuPercent + "%", cpuPercent);

        ActivityManager activityManager = (ActivityManager) getContext()
            .getSystemService(Context.ACTIVITY_SERVICE);
        if (activityManager != null) {
            activityManager.getMemoryInfo(memoryInfo);
            long total = memoryInfo.totalMem;
            long used = Math.max(0L, total - memoryInfo.availMem);
            int percent = total <= 0 ? -1 : (int) Math.min(100L, used * 100L / total);
            memoryRow.setValue(
                String.format(Locale.ROOT, "%.1f / %.1f GB",
                    used / 1073741824.0, total / 1073741824.0),
                percent);
        } else {
            memoryRow.setValue("--", -1);
        }

        try {
            StatFs statFs = new StatFs(Environment.getDataDirectory().getAbsolutePath());
            long total = statFs.getTotalBytes();
            long free = statFs.getAvailableBytes();
            long used = Math.max(0L, total - free);
            int percent = total <= 0 ? -1 : (int) Math.min(100L, used * 100L / total);
            storageRow.setValue(percent < 0 ? "--" : percent + "%", percent);
        } catch (RuntimeException ignored) {
            storageRow.setValue("--", -1);
        }

        updateNetwork();
    }

    private int readCpuPercent() {
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/stat"))) {
            String line = reader.readLine();
            if (line == null || !line.startsWith("cpu ")) return -1;
            String[] fields = line.trim().split("\\s+");
            if (fields.length < 5) return -1;

            long total = 0L;
            for (int i = 1; i < fields.length; i++) {
                total += Long.parseLong(fields[i]);
            }
            long idle = Long.parseLong(fields[4]);
            if (fields.length > 5) idle += Long.parseLong(fields[5]);

            int percent = -1;
            if (previousCpuTotal >= 0 && total > previousCpuTotal) {
                long totalDelta = total - previousCpuTotal;
                long idleDelta = Math.max(0L, idle - previousCpuIdle);
                percent = (int) Math.max(0L, Math.min(100L,
                    (totalDelta - idleDelta) * 100L / totalDelta));
            }
            previousCpuTotal = total;
            previousCpuIdle = idle;
            return percent;
        } catch (IOException | NumberFormatException | SecurityException ignored) {
            return -1;
        }
    }

    private void updateNetwork() {
        ConnectivityManager connectivityManager = (ConnectivityManager) getContext()
            .getSystemService(Context.CONNECTIVITY_SERVICE);
        boolean online = false;
        if (connectivityManager != null) {
            try {
                NetworkInfo networkInfo = connectivityManager.getActiveNetworkInfo();
                online = networkInfo != null && networkInfo.isConnected();
            } catch (SecurityException ignored) {
                online = false;
            }
        }

        long now = System.currentTimeMillis();
        long tx = TrafficStats.getTotalTxBytes();
        long rx = TrafficStats.getTotalRxBytes();
        double txRate = -1.0;
        double rxRate = -1.0;
        if (previousNetworkSampleTime > 0
            && tx >= 0
            && rx >= 0
            && previousTxBytes >= 0
            && previousRxBytes >= 0
            && tx >= previousTxBytes
            && rx >= previousRxBytes) {
            long elapsed = Math.max(1L, now - previousNetworkSampleTime);
            txRate = (tx - previousTxBytes) * 1000.0 / elapsed / 1024.0;
            rxRate = (rx - previousRxBytes) * 1000.0 / elapsed / 1024.0;
        }
        previousTxBytes = tx;
        previousRxBytes = rx;
        previousNetworkSampleTime = now;

        String status = online ? "ONLINE" : "OFFLINE";
        if (txRate < 0.0 || rxRate < 0.0) {
            networkValue.setText(status + "  ↑ --  ↓ --");
        } else {
            networkValue.setText(String.format(Locale.ROOT,
                "%s  ↑ %.1f KB/s  ↓ %.1f KB/s", status, txRate, rxRate));
            networkSparkline.addSample((float) (txRate + rxRate));
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private final class MetricRow extends LinearLayout {
        private final TextView valueView;
        private final GaugeView gaugeView;

        MetricRow(Context context, String label) {
            super(context);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);

            TextView labelView = new TextView(context);
            labelView.setText(label);
            labelView.setTextColor(HUD_TEXT);
            labelView.setTextSize(7);
            labelView.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
            addView(labelView, new LayoutParams(dp(38), LayoutParams.MATCH_PARENT));

            valueView = new TextView(context);
            valueView.setText("--");
            valueView.setTextColor(HUD_CYAN);
            valueView.setTextSize(7);
            valueView.setTypeface(android.graphics.Typeface.MONOSPACE);
            valueView.setSingleLine(true);
            addView(valueView, new LayoutParams(dp(92), LayoutParams.MATCH_PARENT));

            gaugeView = new GaugeView(context);
            LayoutParams gaugeParams = new LayoutParams(0, dp(5), 1f);
            gaugeParams.setMargins(dp(3), 0, 0, 0);
            addView(gaugeView, gaugeParams);
        }

        void setValue(String value, int progress) {
            valueView.setText(value);
            gaugeView.setProgress(progress);
        }
    }

    private final class GaugeView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int progress = -1;

        GaugeView(Context context) {
            super(context);
        }

        void setProgress(int value) {
            progress = Math.max(-1, Math.min(100, value));
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float height = getHeight();
            float radius = height / 2f;
            paint.setColor(0x3300B4D8);
            canvas.drawRoundRect(0, 0, getWidth(), height, radius, radius, paint);
            if (progress <= 0) return;
            float width = getWidth() * progress / 100f;
            paint.setColor(HUD_CYAN);
            canvas.drawRoundRect(0, 0, width, height, radius, radius, paint);
        }
    }

    private static final class SparklineView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final List<Float> samples = new ArrayList<>();

        SparklineView(Context context) {
            super(context);
            paint.setColor(HUD_CYAN);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void addSample(float value) {
            samples.add(Math.max(0f, value));
            while (samples.size() > 20) samples.remove(0);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (samples.isEmpty()) return;
            float max = 1f;
            for (Float sample : samples) max = Math.max(max, sample);
            float width = getWidth();
            float height = getHeight();
            path.reset();
            for (int i = 0; i < samples.size(); i++) {
                float x = samples.size() == 1 ? width : width * i / (samples.size() - 1f);
                float y = height - height * samples.get(i) / max;
                if (i == 0) path.moveTo(x, y);
                else path.lineTo(x, y);
            }
            canvas.drawPath(path, paint);
        }
    }
}
