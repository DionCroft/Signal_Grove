package org.hermesmobile.app.local;

import android.os.Build;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Timer;
import java.util.TimerTask;
import org.json.JSONObject;

/**
 * Standalone emulator probe. Links the app's unmodified JNI engine, without the app or a gateway.
 * Keep this outside every Android source set. Never use an installed app directory.
 */
public final class NativeLlmBindings {
    private static final File ROOT = new File("/data/local/tmp/grove-selection");
    private static final String PACKET = "c69360b81f502b1d245159cf619f07e5e5af116ca00f267c1bdfa96954acf06f";
    private static final String QWEN = "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db";
    private static final String LFM3 = "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452";
    private static final String CONSTRAINED = "2b08299e6d06ceaee2f23c2654f775ce4e4ddf445253b9910e44ae79fff7b687";
    private static final int LIMIT = 128;
    private final boolean constrained;

    private NativeLlmBindings(boolean constrained) {
        this.constrained = constrained;
    }

    private native long create(String libraryDirectory);
    private native int load(long engine, String path, int context, int threads, long operation);
    private native int countPrompt(long engine, String[] roles, byte[][] text, long operation);
    private native int generate(long engine, String[] roles, byte[][] text, String[] helpers,
                                int limit, long operation, Sink sink, long[] sample);
    private native void cancel(long engine, long operation);
    private native void dispose(long engine);

    public static final class Sink {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();

        public boolean onBytes(byte[] part) {
            if (output.size() + part.length > 4096) return false;
            output.write(part, 0, part.length);
            return true;
        }
    }

    private static void verify(File file, String expected) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream source = new FileInputStream(file)) {
            byte[] buffer = new byte[262144];
            int size;
            while ((size = source.read(buffer)) > 0) digest.update(buffer, 0, size);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        if (!expected.contentEquals(hex)) throw new IllegalStateException("Unexpected input digest");
    }

    private JSONObject answer(long engine, JSONObject probe, int number) throws Exception {
        String[] roles = {"user"};
        byte[][] text = {probe.getString("prompt").getBytes(StandardCharsets.UTF_8)};
        String[] choices = new String[0];
        if (constrained) {
            // This is the digest-checked list of offered IDs, never a model answer.
            org.json.JSONArray offered = probe.getJSONArray("choices");
            if (offered.length() < 4 || offered.length() > 5) throw new IllegalStateException("Offer count");
            choices = new String[offered.length()];
            for (int i = 0; i < choices.length; i++) {
                choices[i] = offered.getString(i);
                if (!choices[i].startsWith(probe.getString("id") + "."))
                    throw new IllegalStateException("Offer belongs to another observation");
            }
        }
        long operation = 2L * number;
        long started = System.nanoTime();
        int tokens = countPrompt(engine, roles, text, operation);
        long[] sample = new long[2];
        String status = tokens > 1024 ? "over_budget" : "error";
        String output = "";
        if (tokens > 0 && tokens <= 1024) {
            Sink sink = new Sink();
            Timer timeout = new Timer(true);
            int result;
            try {
                timeout.schedule(new TimerTask() {
                    @Override public void run() { NativeLlmBindings.this.cancel(engine, operation + 1); }
                }, 180000);
                result = generate(engine, roles, text, choices, LIMIT, operation + 1, sink, sample);
            } finally {
                timeout.cancel();
            }
            if (result == 0 || result == 5) {
                output = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(sink.output.toByteArray())).toString();
                status = result == 5 ? "over_budget" : "ok";
            } else if (result == 1) {
                status = "timeout";
            }
        }
        long elapsed = (System.nanoTime() - started) / 1000000;
        if (elapsed > 180000) status = "timeout";
        return new JSONObject().put("id", probe.getString("id")).put("output", output)
                .put("input_tokens", Math.max(0, tokens)).put("output_tokens", sample[0])
                .put("latency_ms", elapsed).put("status", status);
    }

    private static void record(FileOutputStream file, JSONObject row) throws Exception {
        file.write((row.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        file.getFD().sync();
    }

    private void run(String name) throws Exception {
        File model = new File(ROOT, name + ".gguf");
        File packet = new File(ROOT, constrained ? "constrained.jsonl" : "public.jsonl");
        File journal = new File(ROOT, name + (constrained ? "-choices.jsonl" : ".jsonl"));
        String digest = constrained ? CONSTRAINED : PACKET;
        verify(packet, digest);
        verify(model, name.equals("qwen") ? QWEN : LFM3);
        System.load(new File(ROOT, "libsignal_grove_llm.so").getAbsolutePath());
        long engine = create(ROOT.getAbsolutePath());
        if (engine == 0) throw new IllegalStateException("No engine");
        try {
            if (load(engine, model.getAbsolutePath(), 4096, 4, 1L) != 0)
                throw new IllegalStateException("Model load failed");
            if (!journal.createNewFile()) throw new IllegalStateException("Journal already exists");
            try (FileOutputStream stream = new FileOutputStream(journal);
                 BufferedReader input = new BufferedReader(new InputStreamReader(
                         new FileInputStream(packet), StandardCharsets.UTF_8))) {
                String schema = constrained ? "grove-constrained-v1" : "grove-planner-selection-v1";
                record(stream, new JSONObject().put("schema", schema)
                        .put("scope", "selection_only").put("suite_sha256", digest));
                for (int number = 1; number <= 32; number++) {
                    JSONObject row = answer(engine, new JSONObject(input.readLine()), number);
                    record(stream, row);
                    System.out.println(number + " " + row.getString("status") + " " + row.getLong("latency_ms"));
                }
                if (input.readLine() != null) throw new IllegalStateException("Unexpected extra prompt");
            }
        } finally {
            dispose(engine);
        }
    }

    public static void main(String[] args) throws Exception {
        if (!Build.HARDWARE.startsWith("ranchu") || !"x86_64".equals(Build.SUPPORTED_ABIS[0])
                || !(args.length == 1 || (args.length == 2 && args[1].equals("--choices")))
                || !(args[0].equals("lfm3") || args[0].equals("qwen")))
            throw new IllegalArgumentException("Expected a disposable x86_64 emulator and a listed model");
        new NativeLlmBindings(args.length == 2).run(args[0]);
    }
}
