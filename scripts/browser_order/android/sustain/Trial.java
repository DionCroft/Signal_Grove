package org.hermesmobile.app.local;

import android.os.Build;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/** A paced, repeatable resource workload. Never exports, interprets or acts on generated text. */
final class Trial implements Runnable {
    private static final String PACKET = "2b08299e6d06ceaee2f23c2654f775ce4e4ddf445253b9910e44ae79fff7b687";
    private static final String QWEN = "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db";
    private static final String LFM = "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452";
    private static final String ARM = "97bfb9fc92a44855af0f209752434d635fe7028395ef838c33347b685c6edbb7";
    private static final String X86 = "7a564b499aa8e479f6283ff251dce55f79cbe494057cde3009088294d2ac40f9";
    private static final long SLOT = 30000;
    private final TrialActivity activity;
    private final boolean rehearsal;
    private final String name;
    private final int slots;
    private final NativeLlmBindings engine;
    private final AtomicReference<String> reason = new AtomicReference<>();
    private final ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor();
    private final long origin = now();
    private volatile long deadline = origin + 180000;
    private volatile long steady;
    private FileOutputStream journal;
    private int brightness = -1;

    Trial(TrialActivity activity, boolean rehearsal, String name) {
        this.activity = activity;
        this.rehearsal = rehearsal;
        this.name = name;
        slots = rehearsal ? 3 : 60;
        engine = name.equals("idle") ? null : new NativeLlmBindings();
    }

    private static long now() { return SystemClock.elapsedRealtime(); }

    void stop(String code) {
        if (reason.compareAndSet(null, code) && engine != null) engine.interrupt();
    }

    private void check() throws InterruptedException {
        if (now() >= deadline) stop("timeout");
        if (reason.get() != null) throw new InterruptedException();
    }

    private synchronized long write(String kind, JSONObject data) throws Exception {
        long time = now();
        data.put("kind", kind).put("at_ms", time - origin);
        journal.write((data.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        journal.getFD().sync();
        return time;
    }

    private synchronized long snapshot(String kind) throws Exception {
        JSONObject reading = Health.read(activity);
        String problem = Health.stopReason(reading, rehearsal);
        if (problem != null) stop(problem);
        if (!rehearsal && problem == null) {
            if (brightness < 0) brightness = reading.getInt("brightness");
            if (brightness != reading.getInt("brightness")) stop("brightness_changed");
        }
        return write(kind, reading);
    }

    private void tick() {
        if (reason.get() != null) return;
        try {
            if (now() >= deadline) stop("timeout");
            snapshot("sample");
            long start = steady;
            if (start != 0) activity.update("Offline workload\n" + Math.min(slots * 30, (now() - start) / 1000)
                    + " / " + slots * 30 + " seconds");
        } catch (Exception e) {
            stop("monitor_error");
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        for (byte value : bytes) result.append(String.format(Locale.ROOT, "%02x", value & 255));
        return result.toString();
    }

    private void verify(File file, String hash) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[262144];
        try (FileInputStream input = new FileInputStream(file)) {
            int size;
            while ((size = input.read(buffer)) > 0) {
                check();
                digest.update(buffer, 0, size);
            }
        }
        if (!hash.equals(hex(digest.digest()))) throw new IllegalArgumentException();
    }

    private String[] packet() throws Exception {
        try (java.io.InputStream source = activity.getAssets().open("constrained.jsonl")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] part = new byte[8192];
            int size;
            while ((size = source.read(part)) > 0) {
                if (bytes.size() + size > 262144) throw new IllegalArgumentException();
                bytes.write(part, 0, size);
            }
            if (!PACKET.equals(hex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()))))
                throw new IllegalArgumentException();
            String[] probes = bytes.toString("UTF-8").split("\n");
            if (probes.length != 32) throw new IllegalArgumentException();
            return probes;
        }
    }

    private void waitFor(long until) throws Exception {
        for (;;) {
            check();
            long left = until - now();
            if (left <= 0) return;
            Thread.sleep(Math.min(100, left));
        }
    }

    private void workload() throws Exception {
        JSONObject baseline = Health.read(activity);
        String issue = Health.stopReason(baseline, rehearsal);
        write("baseline", baseline);
        if (issue != null) stop(issue);
        if (!rehearsal && issue == null) brightness = baseline.getInt("brightness");
        if (engine != null && baseline.getLong("available_kib") < (name.equals("qwen") ? 1194L : 2258L) * 1024)
            stop("load_memory");
        check();
        monitor.scheduleAtFixedRate(this::tick, 3, 3, TimeUnit.SECONDS);
        String[] rows = packet();
        if (engine != null) {
            String directory = activity.getApplicationInfo().nativeLibraryDir;
            File model = new File(activity.getFilesDir(), name + ".gguf");
            verify(new File(directory, "libsignal_grove_llm.so"), rehearsal ? X86 : ARM);
            verify(model, name.equals("qwen") ? QWEN : LFM);
            JSONObject beforeLoad = Health.read(activity);
            String trouble = Health.stopReason(beforeLoad, rehearsal);
            if (trouble != null) stop(trouble);
            if (beforeLoad.getLong("available_kib") < (name.equals("qwen") ? 1194L : 2258L) * 1024)
                stop("load_memory");
            write("sample", beforeLoad);
            check();
            engine.open(directory, model.getAbsolutePath(), reason);
        }
        check();
        steady = snapshot("ready");
        for (int i = 0; i < slots; i++) {
            long target = steady + SLOT * i;
            deadline = target + 25000;
            waitFor(target);
            // Identical questions in the first and last five minutes of each physical trial.
            int row = i >= 50 ? i - 50 : i % rows.length;
            JSONObject probe = new JSONObject(rows[row]);
            long started = now();
            if (started - target > 1000) stop("late_slot");
            check();
            JSONObject result = engine == null ? new JSONObject().put("status", "idle")
                    : engine.measure(probe, i);
            check();
            write("slot", result.put("slot", i).put("row", row).put("start_ms", started - origin));
            check();
        }
        long end = steady + slots * SLOT;
        deadline = end + 2000;
        waitFor(end);
        snapshot("end");
        check();
    }

    @Override public void run() {
        String id = UUID.randomUUID().toString();
        File file = new File(activity.getFilesDir(), id + ".jsonl");
        String result = "Incomplete trial. Check the journal.";
        try {
            if (!file.createNewFile()) throw new IllegalStateException();
            try (FileOutputStream output = new FileOutputStream(file)) {
                journal = output;
                write("start", new JSONObject().put("schema", "grove-sustain-v1").put("id", id)
                        .put("mode", rehearsal ? "rehearsal" : "unplugged").put("condition", name)
                        .put("sdk", Build.VERSION.SDK_INT).put("duration_ms", slots * SLOT)
                        .put("build", hex(MessageDigest.getInstance("SHA-256").digest(
                                Build.FINGERPRINT.getBytes(StandardCharsets.UTF_8))))
                        .put("packet", PACKET).put("library", engine == null ? JSONObject.NULL : rehearsal ? X86 : ARM)
                        .put("model", engine == null ? JSONObject.NULL : name.equals("qwen") ? QWEN : LFM));
                try {
                    workload();
                } catch (Exception | LinkageError failure) {
                    stop("workload_error");
                } finally {
                    monitor.shutdownNow();
                    if (engine != null) engine.close();
                }
                if (!monitor.awaitTermination(5, TimeUnit.SECONDS)) throw new IllegalStateException();
                snapshot("disposed");
                String problem = reason.get();
                write("finish", new JSONObject().put("reason", problem == null ? "finished" : problem));
                result = (problem == null ? "Trial finished" : "Trial stopped · " + problem)
                        + "\nJournal " + id.substring(0, 8);
            }
        } catch (Exception | LinkageError e) {
            stop("journal_error");
            result = "Incomplete trial. Check the journal.";
        }
        activity.finishTrial(result);
    }
}
