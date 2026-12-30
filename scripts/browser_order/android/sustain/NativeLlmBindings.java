package org.hermesmobile.app.local;

import android.os.SystemClock;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/** Local probe of the existing app JNI. Only timing and counts leave the sink. */
final class NativeLlmBindings {
    private native long create(String directory);
    private native int load(long engine, String path, int context, int threads, long operation);
    private native int countPrompt(long engine, String[] roles, byte[][] text, long operation);
    private native int generate(long engine, String[] roles, byte[][] text, String[] choices,
                                int limit, long operation, Sink sink, long[] sample);
    private native void cancel(long engine, long operation);
    private native void dispose(long engine);
    private volatile long handle;

    static final class Sink {
        long first = -1;
        public boolean onBytes(byte[] part) {
            if (first < 0 && !new String(part, StandardCharsets.UTF_8).trim().isEmpty())
                first = SystemClock.elapsedRealtime();
            return true;
        }
    }

    void open(String directory, String model, java.util.concurrent.atomic.AtomicReference<String> stopped) {
        System.loadLibrary("signal_grove_llm");
        handle = create(directory);
        if (handle == 0 || stopped.get() != null || load(handle, model, 4096, 4, 1) != 0)
            throw new IllegalStateException("Load failed");
    }

    void interrupt() {
        long current = handle;
        if (current != 0) cancel(current, Long.MAX_VALUE);
    }

    void close() {
        if (handle != 0) dispose(handle);
        handle = 0;
    }

    JSONObject measure(JSONObject probe, int slot) throws Exception {
        String[] roles = {"user"};
        byte[][] input = {probe.getString("prompt").getBytes(StandardCharsets.UTF_8)};
        JSONArray offered = probe.getJSONArray("choices");
        String[] choices = new String[offered.length()];
        for (int i = 0; i < choices.length; i++) choices[i] = offered.getString(i);
        long operation = 2L + slot * 2L;
        Sink sink = new Sink();
        long[] sample = new long[2];
        long start = SystemClock.elapsedRealtime();
        int tokens = countPrompt(handle, roles, input, operation);
        if (tokens <= 0 || tokens > 1024) throw new IllegalStateException("Invalid input budget");
        int code = generate(handle, roles, input, choices, 128, operation + 1, sink, sample);
        long elapsed = SystemClock.elapsedRealtime() - start;
        if (code != 0 && code != 5) throw new IllegalStateException("Generation interrupted");
        return new JSONObject().put("input_tokens", tokens).put("sampled", sample[0])
                .put("native_ns", sample[1]).put("latency_ms", elapsed)
                .put("first_ms", sink.first < 0 ? JSONObject.NULL : sink.first - start)
                .put("status", code == 5 ? "limit" : sink.first < 0 ? "empty" : "ok");
    }
}
