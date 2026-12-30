package org.hermesmobile.app.local;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Debug;
import android.os.PowerManager;
import android.provider.Settings;

import java.util.function.IntSupplier;
import org.json.JSONObject;

/** Self-only measurements for the foreground lab. Never changes the device settings. */
final class Health {
    private Health() {}

    private static Object optional(IntSupplier sensor, int min, int max) {
        try {
            int value = sensor.getAsInt();
            if (value >= min && value <= max) return value;
        } catch (SecurityException | UnsupportedOperationException unavailable) {
            // An unavailable sensor is different from a measured zero.
        }
        return JSONObject.NULL;
    }

    private static Object charging(Intent battery) {
        switch (battery.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)) {
            case BatteryManager.BATTERY_STATUS_CHARGING:
            case BatteryManager.BATTERY_STATUS_FULL:
                return true;
            case BatteryManager.BATTERY_STATUS_DISCHARGING:
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING:
                return false;
            default:
                return JSONObject.NULL;
        }
    }

    static JSONObject read(Activity activity) throws Exception {
        Intent battery = activity.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery == null || !battery.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true))
            throw new IllegalStateException("No battery reading");
        int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        if (scale <= 0 || level < 0 || level > scale) throw new IllegalStateException("Invalid battery level");

        PowerManager power = activity.getSystemService(PowerManager.class);
        BatteryManager meter = activity.getSystemService(BatteryManager.class);
        ActivityManager.MemoryInfo device = new ActivityManager.MemoryInfo();
        activity.getSystemService(ActivityManager.class).getMemoryInfo(device);
        Debug.MemoryInfo process = new Debug.MemoryInfo();
        Debug.getMemoryInfo(process);
        if (process.getTotalPss() <= 0 || device.availMem < 0)
            throw new IllegalStateException("No memory reading");

        int temperature = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
        int plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
        Object thermal = JSONObject.NULL;
        if (Build.VERSION.SDK_INT >= 29)
            thermal = optional(power::getCurrentThermalStatus, 0, PowerManager.THERMAL_STATUS_SHUTDOWN);

        return new JSONObject()
                .put("pss_kib", process.getTotalPss())
                .put("available_kib", device.availMem / 1024)
                .put("low_memory", device.lowMemory)
                .put("level", (int) (level * 100L / scale))
                .put("charge_uah", meter == null ? JSONObject.NULL :
                        optional(() -> meter.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
                                1, Integer.MAX_VALUE))
                .put("temp_deci_c", temperature == Integer.MIN_VALUE ? JSONObject.NULL : temperature)
                .put("plugged", plugged < 0 ? JSONObject.NULL : plugged)
                .put("charging", charging(battery))
                .put("thermal", thermal)
                .put("interactive", power.isInteractive())
                .put("brightness", optional(() -> Settings.System.getInt(activity.getContentResolver(),
                        Settings.System.SCREEN_BRIGHTNESS, -1), 0, 255))
                .put("brightness_mode", optional(() -> Settings.System.getInt(activity.getContentResolver(),
                        Settings.System.SCREEN_BRIGHTNESS_MODE, -1), 0, 1));
    }

    /** A rehearsal on an emulator may be powered and lack thermal or brightness readings. */
    static String stopReason(JSONObject reading, boolean rehearsal) throws Exception {
        if (reading.optInt("thermal", -1) >= PowerManager.THERMAL_STATUS_SEVERE) return "severe_thermal";
        if (reading.optInt("temp_deci_c", Integer.MIN_VALUE) >= 410) return "hot_battery";
        if (reading.getBoolean("low_memory") || reading.getLong("available_kib") < 512L * 1024)
            return "low_memory";
        if (!reading.getBoolean("interactive")) return "screen_off";
        if (reading.getInt("level") < 20) return "low_battery";
        if (rehearsal) return null;
        if (reading.optInt("plugged", 0) != 0 || reading.optBoolean("charging", false)) return "external_power";
        if (reading.isNull("plugged") || reading.isNull("charging")) return "unknown_power";
        if (reading.isNull("temp_deci_c")) return "unknown_temperature";
        if (reading.isNull("thermal")) return "unknown_thermal";
        if (reading.isNull("brightness") || reading.isNull("brightness_mode")) return "unknown_brightness";
        if (reading.getInt("brightness_mode") != Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            return "auto_brightness";
        return null;
    }
}
