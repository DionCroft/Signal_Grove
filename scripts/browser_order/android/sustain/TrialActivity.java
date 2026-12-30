package org.hermesmobile.app.local;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.concurrent.atomic.AtomicBoolean;

/** One explicit start per process. No intent data, network, existing app data or background work. */
public final class TrialActivity extends Activity {
    private static final AtomicBoolean USED = new AtomicBoolean();
    private Trial trial;
    private TextView status;
    private Runnable removeThermal;
    private boolean listening;
    private final BroadcastReceiver power = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent signal) {
            if (Intent.ACTION_SCREEN_OFF.equals(signal.getAction())) trial.stop("screen_off");
            else if (Intent.ACTION_POWER_CONNECTED.equals(signal.getAction())) trial.stop("external_power");
        }
    };

    private static class Thermal {
        static Runnable watch(PowerManager manager, Trial trial) {
            PowerManager.OnThermalStatusChangedListener listener = value -> {
                if (value >= PowerManager.THERMAL_STATUS_SEVERE) trial.stop("severe_thermal");
            };
            manager.addThermalStatusListener(listener);
            return () -> manager.removeThermalStatusListener(listener);
        }
    }

    private void release() {
        if (listening) {
            unregisterReceiver(power);
            listening = false;
        }
        if (removeThermal != null) {
            removeThermal.run();
            removeThermal = null;
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER);
        column.setPadding(40, 70, 40, 70);
        status = new TextView(this);
        status.setGravity(Gravity.CENTER);
        status.setTextSize(18);
        column.addView(status);
        setContentView(column);
        boolean emulator = Build.VERSION.SDK_INT == 26 && Build.HARDWARE.startsWith("ranchu")
                && "x86_64".equals(Build.SUPPORTED_ABIS[0]);
        if (USED.get() || state != null) {
            status.setText("Trial closed. Check the journal and use a fresh process.");
            return;
        }
        if (!emulator && (!"arm64-v8a".equals(Build.SUPPORTED_ABIS[0]) || Build.VERSION.SDK_INT < 29)) {
            status.setText("Unsupported test device.");
            return;
        }
        status.setText(emulator ? "Offline emulator rehearsal · 90 seconds"
                : "Offline lab · 30 minutes\nDisconnect power. Use manual brightness.\nStay with the phone. Stop on any warning.");
        for (String name : new String[]{"idle", "qwen", "lfm3"}) {
            Button start = new Button(this);
            start.setText("Start " + name);
            column.addView(start);
            start.setOnClickListener(view -> {
                if (!hasWindowFocus() || isInMultiWindowMode()) {
                    update("Open the trial full screen.");
                    return;
                }
                if (!USED.compareAndSet(false, true)) return;
                column.removeViews(1, column.getChildCount() - 1);
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                trial = new Trial(this, emulator, name);
                Button stop = new Button(this);
                stop.setText("Stop trial");
                stop.setOnClickListener(button -> trial.stop("cancelled"));
                column.addView(stop);
                update("Preparing trial");
                try {
                    IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
                    filter.addAction(Intent.ACTION_POWER_CONNECTED);
                    registerReceiver(power, filter);
                    listening = true;
                    if (!emulator) removeThermal = Thermal.watch(getSystemService(PowerManager.class), trial);
                } catch (RuntimeException e) {
                    trial.stop("monitor_error");
                }
                new Thread(trial, "offline-trial").start();
            });
        }
    }

    void update(String text) {
        runOnUiThread(() -> status.setText(text));
    }

    void finishTrial(String message) {
        runOnUiThread(() -> {
            release();
            ((LinearLayout) status.getParent()).removeViewAt(1);
            status.setText(message);
        });
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (trial != null && !focused) trial.stop("focus_lost");
    }

    @Override public void onMultiWindowModeChanged(boolean multi, android.content.res.Configuration config) {
        super.onMultiWindowModeChanged(multi, config);
        if (trial != null && multi) trial.stop("multi_window");
    }

    @Override protected void onDestroy() {
        release();
        super.onDestroy();
    }

    @Override protected void onPause() {
        if (trial != null) trial.stop("background");
        super.onPause();
    }
}
