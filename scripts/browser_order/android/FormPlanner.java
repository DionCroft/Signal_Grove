package org.hermesmobile.app.local;

import android.os.Build;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Deterministic lab proposal for one witnessed form. No access to the browser or approvals. */
public final class FormPlanner {
    private FormPlanner() {}

    private static final Pattern OBSERVATION = Pattern.compile(
            "(r[0-9a-f]{12}) (e[0-9a-f]{6}) (e[0-9a-f]{6}) (e[0-9a-f]{6}) ([-23]) ([-AB])\n");

    static String propose(InputStream input) throws IOException {
        // One revision, three controls, two values, five spaces and LF. Require EOF before replying.
        byte[] packet = new byte[13 + 3 * 7 + 2 + 5 + 1];
        new DataInputStream(input).readFully(packet);
        Matcher m = OBSERVATION.matcher(new String(packet, StandardCharsets.US_ASCII));
        if (input.read() != -1 || !m.matches()) throw new IllegalArgumentException("Invalid form packet");
        String revision = m.group(1), fill = m.group(2), pickup = m.group(3), review = m.group(4);
        if (fill.equals(pickup) || fill.equals(review) || pickup.equals(review))
            throw new IllegalArgumentException("Ambiguous form controls");

        // Only fixed hex identifiers reach JSON. Never replace a conflicting or out-of-order value.
        String start = "{\"revision\":\"" + revision + "\",\"op\":\"";
        switch (m.group(5) + m.group(6)) {
            case "--": return start + "fill\",\"element\":\"" + fill + "\",\"value\":3}";
            case "3-": return start + "choose\",\"element\":\"" + pickup + "\"}";
            case "3B": return start + "request_review\",\"element\":\"" + review + "\"}";
            default: return start + "stop\"}";
        }
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 0 || Build.VERSION.SDK_INT != 26 || !Build.HARDWARE.startsWith("ranchu")
                || !"x86_64".equals(Build.SUPPORTED_ABIS[0]) || android.os.Process.myUid() != 2000)
            throw new IllegalArgumentException("Dedicated API 26 emulator only");
        System.out.println(propose(System.in));
    }
}
