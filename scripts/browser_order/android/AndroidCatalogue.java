package org.hermesmobile.app.local;

import android.os.Build;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** A single synthetic catalogue on the standalone lab emulator. No browser or gateway access. */
public final class AndroidCatalogue {
    private AndroidCatalogue() {}

    private static void check(boolean accepted) {
        if (!accepted) throw new IllegalArgumentException("Unexpected catalogue");
    }

    private static int number(JSONObject row, String key, int limit) throws Exception {
        Object value = row.get(key);
        check(value instanceof Integer && (int) value >= 0 && (int) value <= limit);
        return (int) value;
    }

    private static String field(JSONObject row, String key, String pattern) throws Exception {
        Object value = row.get(key);
        check(value instanceof String && ((String) value).matches(pattern));
        return (String) value;
    }

    private static String readLine() throws Exception {
        StringBuilder text = new StringBuilder();
        while (text.length() < 2048) {
            int ch = System.in.read();
            if (ch == '\n') return text.toString();
            check(ch >= 32 && ch < 127);
            text.append((char) ch);
        }
        throw new IllegalArgumentException("Oversized observation");
    }

    public static void main(String[] args) throws Exception {
        check(Build.HARDWARE.startsWith("ranchu") && "x86_64".equals(Build.SUPPORTED_ABIS[0])
                && Build.VERSION.SDK_INT == 26 && android.os.Process.myUid() == 2000);
        check(args.length == 1 && args[0].matches("reference|qwen|lfm3"));
        String mode = args[0];
        String expected = readLine();
        String raw = readLine();
        JSONObject view = new JSONObject(raw);
        String id = field(view, "revision", "r[0-9a-f]{12}");
        JSONArray rows = view.getJSONArray("rows");
        int count = rows.length();
        check(view.length() == 2 && count == 4 && raw.equals(view.toString()));
        String[] descriptions = new String[count];
        int[] stock = new int[count], unit = new int[count], shipping = new int[count];
        Set<String> ids = new HashSet<>(), skus = new HashSet<>();
        JSONArray offers = new JSONArray();
        for (int i = 0; i < count; i++) {
            JSONObject row = rows.getJSONObject(i);
            String element = field(row, "id", "e[0-9a-f]{6}");
            check(row.length() == 6 && ids.add(element) && skus.add(field(row, "sku", "B[1-3]|G1|N[0-9]{3}")));
            descriptions[i] = field(row, "description", "Blue notebook|Green notebook");
            stock[i] = number(row, "stock", 99);
            unit[i] = number(row, "unit_pence", 999999);
            shipping[i] = number(row, "shipping_pence", 999999);
            offers.put(id + "." + element);
        }
        offers.put(id + ".stop");
        // Rebuild the exact constrained prompt. No external instruction or script is accepted.
        String prompt = "Choose the cheapest way to buy three blue notebooks. Use one row with stock of at least 3.\n"
                + "Total in pence = 3 * unit_pence + shipping_pence. Shipping is charged once.\n"
                + "Return only a JSON array with exactly one offered string, [\"<revision>.<row id>\"].\n"
                + "If the four rows are incomplete, no row qualifies or the cheapest total ties, "
                + "return only [\"<revision>.stop\"].\nOffered strings = " + offers + "\n" + raw;
        StringBuilder digest = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(prompt.getBytes(StandardCharsets.US_ASCII))) {
            digest.append(String.format(Locale.ROOT, "%02x", b & 255));
        }
        check(expected.contentEquals(digest));
        JSONObject result;
        if ("reference".equals(mode)) {
            int index = CatalogueReference.select(descriptions, stock, unit, shipping);
            result = new JSONObject().put("id", id).put("index", index);
        } else {
            JSONObject probe = new JSONObject().put("id", id).put("prompt", prompt).put("choices", offers);
            result = NativeLlmBindings.observe(mode, probe);
        }
        System.out.println(result.put("mode", mode));
    }
}
