package org.hermesmobile.app.local;

import org.json.JSONObject;

/** Standalone Java 8 policy checks. Requires a working org.json implementation or Android. */
public final class HealthTest {
    private static int checks;

    private static JSONObject limits() throws Exception {
        return new JSONObject()
                .put("pss_kib", 1)
                .put("available_kib", 524288L)
                .put("low_memory", false)
                .put("level", 20)
                .put("charge_uah", JSONObject.NULL)
                .put("temp_deci_c", 409)
                .put("plugged", 0)
                .put("charging", false)
                .put("thermal", 2)
                .put("interactive", true)
                .put("brightness", 0)
                .put("brightness_mode", 0);
    }

    private static void expect(JSONObject reading, boolean rehearsal, String expected) throws Exception {
        String actual = Health.stopReason(reading, rehearsal);
        if (expected == null ? actual != null : !expected.equals(actual))
            throw new AssertionError("Expected " + expected + ", received " + actual);
        checks++;
    }

    private static void boundary(String key, Object value, String reason, boolean always) throws Exception {
        JSONObject reading = limits().put(key, value);
        expect(reading, false, reason);
        expect(reading, true, always ? reason : null);
    }

    public static void main(String[] args) throws Exception {
        expect(limits(), false, null);
        expect(limits(), true, null);
        boundary("thermal", 3, "severe_thermal", true);
        boundary("thermal", 6, "severe_thermal", true);
        boundary("temp_deci_c", 410, "hot_battery", true);
        boundary("available_kib", 524287, "low_memory", true);
        boundary("low_memory", true, "low_memory", true);
        boundary("interactive", false, "screen_off", true);
        boundary("level", 19, "low_battery", true);
        boundary("plugged", 2, "external_power", false);
        boundary("charging", true, "external_power", false);
        boundary("plugged", JSONObject.NULL, "unknown_power", false);
        boundary("charging", JSONObject.NULL, "unknown_power", false);
        boundary("temp_deci_c", JSONObject.NULL, "unknown_temperature", false);
        boundary("thermal", JSONObject.NULL, "unknown_thermal", false);
        boundary("brightness", JSONObject.NULL, "unknown_brightness", false);
        boundary("brightness_mode", JSONObject.NULL, "unknown_brightness", false);
        boundary("brightness_mode", 1, "auto_brightness", false);
        expect(limits().put("thermal", 3).put("temp_deci_c", 410).put("plugged", 2), false, "severe_thermal");
        expect(limits().put("thermal", JSONObject.NULL).put("temp_deci_c", 410), true, "hot_battery");
        System.out.println("Passed " + checks + " health checks.");
    }
}
