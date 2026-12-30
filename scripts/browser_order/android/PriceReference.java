package org.hermesmobile.app.local;

import android.os.Build;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** Separate reference process for the price trial. No model, gateway or app data. */
public final class PriceReference {
    private PriceReference() {}

    private static final String PACKET = "b59f0c54203ac21b0ec49cb5ad85b998e75a6dc70610a4fda862032d463a9e8f";

    public static void main(String[] args) throws Exception {
        if (args.length != 0 || !Build.HARDWARE.startsWith("ranchu")
                || !"x86_64".equals(Build.SUPPORTED_ABIS[0])
                || Build.VERSION.SDK_INT != 26 || android.os.Process.myUid() != 2000)
            throw new IllegalArgumentException("Dedicated API 26 emulator only");
        File file = new File("/data/local/tmp/grove-selection/prices.jsonl");
        if (file.length() < 1 || file.length() > 65536) throw new IllegalArgumentException("Packet size");
        byte[] data = new byte[(int) file.length()];
        try (java.io.DataInputStream in = new java.io.DataInputStream(new FileInputStream(file))) {
            in.readFully(data);
            if (in.read() != -1) throw new IllegalArgumentException("Unexpected data");
        }
        StringBuilder hash = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(data))
            hash.append(String.format(Locale.ROOT, "%02x", b & 255));
        if (!PACKET.contentEquals(hash)) throw new IllegalStateException("Packet changed");
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new ByteArrayInputStream(data), StandardCharsets.UTF_8))) {
            for (int i = 0; i < 64; i++) {
                JSONObject probe = new JSONObject(in.readLine());
                JSONArray rows = probe.getJSONArray("prices");
                int n = rows.length();
                String[] items = new String[n];
                int[] stock = new int[n], unit = new int[n], shipping = new int[n];
                for (int j = 0; j < n; j++) {
                    JSONArray r = rows.getJSONArray(j);
                    items[j] = r.getString(0);
                    stock[j] = r.getInt(1);
                    unit[j] = r.getInt(2);
                    shipping[j] = r.getInt(3);
                }
                int index = CatalogueReference.select(items, stock, unit, shipping);
                System.out.println(new JSONObject().put("id", probe.getString("id")).put("index", index));
            }
            if (in.readLine() != null) throw new IllegalArgumentException("Unexpected extra row");
        }
    }
}
