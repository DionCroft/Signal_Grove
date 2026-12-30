package org.hermesmobile.app.local;

import android.os.Build;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** Approved lab fixtures only. No model input, Android app, browser or networking. */
public final class ComparisonReference {
    private ComparisonReference() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 0 || !Build.HARDWARE.startsWith("ranchu")
                || !"x86_64".equals(Build.SUPPORTED_ABIS[0])
                || Build.VERSION.SDK_INT != 26 || android.os.Process.myUid() != 2000)
            throw new IllegalArgumentException("Disposable API 26 emulator only");
        File packet = NativeLlmBindings.differencePacket();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(packet), StandardCharsets.UTF_8))) {
            for (int i = 0; i < 80; ++i) {
                JSONObject question = new JSONObject(reader.readLine());
                JSONObject fields = question.getJSONObject("shown");
                if (fields.length() != 2 || !(fields.get("quantity") instanceof Integer)
                        || !(fields.get("pickup") instanceof String))
                    throw new IllegalArgumentException("Invalid fields");
                int quantity = fields.getInt("quantity");
                String pickup = fields.getString("pickup");
                System.out.println(new JSONObject().put("id", question.getString("id"))
                        .put("label", FormComparison.compare(quantity, pickup))
                        .put("explanation", FormComparison.explain(quantity, pickup)));
            }
            if (reader.readLine() != null) throw new IllegalArgumentException("Unexpected extra question");
        }
    }
}
