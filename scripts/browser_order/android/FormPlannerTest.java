package org.hermesmobile.app.local;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Standalone host checks of the byte protocol and every permitted observation state. */
public final class FormPlannerTest {
    private static final String IDS = "r0123456789ab e000001 e123abc effffff ";
    private static final String PREFIX = "{\"revision\":\"r0123456789ab\",\"op\":\"";
    private static int checks;

    private static ByteArrayInputStream stream(String packet) {
        return new ByteArrayInputStream(packet.getBytes(StandardCharsets.UTF_8));
    }

    private static void expect(String packet, String expected) throws IOException {
        if (!expected.equals(FormPlanner.propose(stream(packet)))) throw new AssertionError("Wrong action");
        checks++;
    }

    private static void reject(String packet) throws IOException {
        try {
            FormPlanner.propose(stream(packet));
            throw new AssertionError("Accepted malformed observation");
        } catch (EOFException | IllegalArgumentException expected) {
            checks++;
        }
    }

    public static void main(String[] args) throws IOException {
        expect(IDS + "- -\n", PREFIX + "fill\",\"element\":\"e000001\",\"value\":3}");
        expect(IDS + "3 -\n", PREFIX + "choose\",\"element\":\"e123abc\"}");
        expect(IDS + "3 B\n", PREFIX + "request_review\",\"element\":\"effffff\"}");
        for (String state : new String[]{"- A", "- B", "2 -", "2 A", "2 B", "3 A"})
            expect(IDS + state + "\n", PREFIX + "stop\"}");
        expect("rffffffffffff e123abc effffff e000001 3 B\n",
                "{\"revision\":\"rffffffffffff\",\"op\":\"request_review\",\"element\":\"e000001\"}");

        String valid = IDS + "3 B\n";
        for (int i = 0; i < valid.length(); i++) reject(valid.substring(0, i));
        for (String suffix : new String[]{"3 B\r\n", "3 B\n\n", "3 B\nx", "3 B\n" + valid,
                "3 B\n\u0000", "3\tB\n", "3  B\n", "３ B\n", "1 B\n", "3 b\n", "3 C\n", "3 0\n"})
            reject(IDS + suffix);
        for (String bad : new String[]{valid.replace('r', 'e'), valid.replace('a', 'A'),
                valid.replace("effffff", "e000001"), valid.replace("e123abc", "e000001"),
                valid.replace("effffff", "e123abc"), valid.replace('f', 'g'), valid.replace('e', '"')})
            reject(bad);
        ByteArrayInputStream oversized = stream(valid + new String(new char[4096]));
        try {
            FormPlanner.propose(oversized);
            throw new AssertionError("Accepted trailing bytes");
        } catch (IllegalArgumentException expected) {
            if (oversized.available() != 4095) throw new AssertionError("Overread trailing bytes");
            checks++;
        }
        System.out.println("Passed " + checks + " form checks.");
    }
}
