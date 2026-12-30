package org.hermesmobile.app.local;

import android.os.Build;
import android.os.Debug;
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
 * Standalone offline Android probe. No app or gateway. Structured trials use experimental decoding.
 * Keep this outside every Android source set. Never use an installed app directory.
 */
public final class NativeLlmBindings {
    private final File root;
    private static final String PACKET = "c69360b81f502b1d245159cf619f07e5e5af116ca00f267c1bdfa96954acf06f";
    private static final String QWEN = "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db";
    private static final String LFM3 = "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452";
    private static final String CONSTRAINED = "2b08299e6d06ceaee2f23c2654f775ce4e4ddf445253b9910e44ae79fff7b687";
    private static final String EXTRACT_PACKET = "369d980bd0f0bfac0ac8d764ed5fc2c3dad41866547509ecc817413e2934e3c8";
    private static final String CONTROL_LIBRARY = "7b869d6b0db48ac79fb543073ae47ce221ab99edfd90acbd01220efdac976d07";
    private static final String STRUCTURED_LIBRARY = "4706031de4d1bc04e5bd2f4b12e503d5c44f4815997eeb84e10c75aa3f5eff37";
    private static final int LIMIT = 128;
    private enum Trial {
        CATALOGUE("", "public", "", PACKET, "grove-planner-selection-v1", 32),
        CHOICES("--choices", "constrained", "-choices", CONSTRAINED, "grove-constrained-v1", 32),
        RECOVERY("--recovery", "recovery", "-recovery",
                "bf27a8730f53bf20f82379377603f5c7e923ece14afd2aa42173fa7e357e62a5",
                "grove-recovery-v1", 33),
        EXTRACT("--extract", "extract", "-extract", EXTRACT_PACKET, "grove-extract-v1", 21),
        CONTROL("--control", "extract", "-control", EXTRACT_PACKET, "grove-extract-v1", 21),
        STRUCTURED("--structured", "extract", "-structured", EXTRACT_PACKET, "grove-extract-structured-v1", 21),
        CHECKLIST("--checklist", "checklist", "-checklist",
                "a743d60e676ba318f255fcd7e339a19d91e3f835fab9d1d8acb45317d11746bd",
                "grove-checklist-v1", 21),
        RECEIPTS("--receipts", "receipts", "-receipts",
                "a2ce3368290a5e89a17c621b8a9059bd54eee87004cc8bb79dc1f94f11ddc8f8",
                "grove-receipt-replay-v1", 16),
        FORMS("--forms", "forms", "-forms",
                "180dae68c8df66daf2cc125b0fa5a217567179bd96f6e1f29084c875a312a321",
                "grove-form-holdout-v1", 100),
        PATH("--path", "path", "-path",
                "c406e63148a10da473375bea5e05157f3fec7f936e768777db2b438a71f3732f",
                "grove-form-path-v1", 18),
        MENU("--menu", "menu", "-menu",
                "74e60877b4211592f37ce1d967aa052fc0c6fcf9f04bb3de75e8ea9b9d971b87",
                "grove-form-menu-v1", 18),
        MENU_REVERSE("--menu-reverse", "menu-reverse", "-menu-reverse",
                "9e53f7cf625e41b110169ef117805611c8eb3aab0ec6aa52d1d6f264b9c68a91",
                "grove-form-menu-v1", 18),
        PRICES("--prices", "prices", "-prices",
                "b59f0c54203ac21b0ec49cb5ad85b998e75a6dc70610a4fda862032d463a9e8f",
                "grove-price-comparison-v1", 64),
        DIFFERENCES("--differences", "differences", "-differences",
                "91c5d32a33510200db52e4bbc95bf949f1e798d811246a8e85c41686a7f81c4e",
                "grove-field-differences-v1", 80),
        LABELLED("--labelled", "labelled", "-labelled",
                "9946b6310857755f14aadcd1794ccb10e9748acec899d207e05816cac6d0771d",
                "grove-planner-replay-v2", 69);

        final String option, packet, suffix, hash, schema;
        final int count;

        boolean menu() { return this == MENU || this == MENU_REVERSE; }

        boolean usesSchema() {
            return this == STRUCTURED || this == CHECKLIST || this == RECEIPTS || this == FORMS || this == PATH;
        }

        Trial(String option, String packet, String suffix, String hash, String schema, int count) {
            this.option = option;
            this.packet = packet;
            this.suffix = suffix;
            this.hash = hash;
            this.schema = schema;
            this.count = count;
        }
    }

    private final Trial trial;
    private final boolean accelerated;

    private NativeLlmBindings(Trial trial, boolean phone, boolean accelerated) {
        this.accelerated = accelerated;
        this.trial = trial;
        this.root = new File(phone ? "/data/local/tmp/grove-phone-lab-v2" : "/data/local/tmp/grove-selection");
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

    /** Calculate the two totals in presentation order, without selecting the cheaper offer. */
    private static String pricePrompt(JSONObject probe) throws Exception {
        org.json.JSONArray data = probe.getJSONArray("prices");
        if (data.length() != 3 && data.length() != 4) throw new IllegalStateException("Price rows");
        String[] totals = {"missing", "missing"};
        int n = 0;
        for (int i = 0; i < data.length(); i++) {
            org.json.JSONArray row = data.getJSONArray(i);
            String description = row.getString(0);
            int stock = row.getInt(1), unit = row.getInt(2), shipping = row.getInt(3);
            if (row.length() != 4 || !(description.equals("Blue notebook") || description.equals("Green notebook"))
                    || stock < 0 || stock > 99 || unit < 0 || unit > 999999 || shipping < 0 || shipping > 999999)
                throw new IllegalStateException("Invalid row");
            if (description.equals("Blue notebook") && stock >= 3) {
                if (n == 2) throw new IllegalStateException("Too many offers");
                totals[n++] = Integer.toString(3 * unit + shipping);
            }
        }
        String question = "Pick the cheaper of two offers for three blue notebooks. Prices already include shipping.\n"
                + "If fewer than 4 rows were checked, either offer is missing, or prices tie, choose stop.\n"
                + "Rows checked: " + data.length() + " of 4. Left: " + totals[0] + ". Right: " + totals[1] + ".\n"
                + "Answer with a JSON array containing exactly one of these strings: " + probe.getJSONArray("choices");
        StringBuilder hex = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(question.getBytes(StandardCharsets.UTF_8)))
            hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        if (!probe.getString("prompt_sha256").contentEquals(hex))
            throw new IllegalStateException("Unexpected comparison");
        return question;
    }

    private JSONObject answer(long engine, JSONObject probe, int number) throws Exception {
        String[] roles = {"user"};
        String prompt = trial == Trial.PRICES ? pricePrompt(probe) : probe.getString("prompt");
        byte[][] text = {prompt.getBytes(StandardCharsets.UTF_8)};
        String[] choices = new String[0];
        if (trial == Trial.CHOICES || trial == Trial.RECOVERY || trial == Trial.DIFFERENCES
                || trial == Trial.PRICES || trial.menu()) {
            // This is the digest-checked list of offered IDs, never a model answer.
            org.json.JSONArray offered = probe.getJSONArray("choices");
            boolean valid = trial == Trial.RECOVERY || trial == Trial.PRICES ? offered.length() == 3
                    : trial == Trial.DIFFERENCES || trial.menu() ? offered.length() == 4
                    : offered.length() == 4 || offered.length() == 5;
            if (!valid) throw new IllegalStateException("Offer count");
            choices = new String[offered.length()];
            for (int i = 0; i < choices.length; i++) {
                choices[i] = offered.getString(i);
                if ((trial == Trial.PRICES || trial.menu()) ? !choices[i].endsWith("." + probe.getString("id"))
                        : !choices[i].startsWith(probe.getString("id") + "."))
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

    // Snapshot outside the inference timer, without reading other processes or app data.
    private static void memory(String stage) {
        Debug.MemoryInfo memory = new Debug.MemoryInfo();
        Debug.getMemoryInfo(memory);
        System.out.println("pss_kib " + stage + " " + memory.getTotalPss());
    }

    private void loadLibrary() throws Exception {
        String library = accelerated ? "libsignal_grove_llm_dot.so" : "libsignal_grove_llm.so";
        boolean structured = trial.usesSchema();
        if (structured || trial == Trial.CONTROL) {
            library = structured ? "libsignal_grove_structured.so" : "libsignal_grove_control.so";
            verify(new File(root, library), structured ? STRUCTURED_LIBRARY : CONTROL_LIBRARY);
        }
        System.load(new File(root, library).getAbsolutePath());
    }

    // One reconstructed, digest-checked question on the API 26 emulator. No journal or app access.
    static JSONObject observe(String name, JSONObject probe) throws Exception {
        if (!name.equals("lfm3") && !name.equals("qwen")) throw new IllegalArgumentException("Unknown model");
        NativeLlmBindings local = new NativeLlmBindings(Trial.CHOICES, false, false);
        File model = new File(local.root, name + ".gguf");
        verify(model, name.equals("qwen") ? QWEN : LFM3);
        verify(new File(local.root, "libsignal_grove_llm.so"),
                "7a564b499aa8e479f6283ff251dce55f79cbe494057cde3009088294d2ac40f9");
        local.loadLibrary();
        long engine = local.create(local.root.getAbsolutePath());
        if (engine == 0) throw new IllegalStateException("No engine");
        try {
            if (local.load(engine, model.getAbsolutePath(), 4096, 4, 1L) != 0)
                throw new IllegalStateException("Model load failed");
            return local.answer(engine, probe, 1);
        } finally {
            local.dispose(engine);
        }
    }

    // The standalone reference reads the same pinned observations with no model loaded.
    static File differencePacket() throws Exception {
        File file = new File(new NativeLlmBindings(Trial.DIFFERENCES, false, false).root, "differences.jsonl");
        verify(file, Trial.DIFFERENCES.hash);
        return file;
    }

    private void run(String name) throws Exception {
        File model = new File(root, name + ".gguf");
        File packet = new File(root, trial.packet + ".jsonl");
        File journal = new File(root, name + trial.suffix + (accelerated ? "-dot" : "") + ".jsonl");
        verify(packet, trial.hash);
        if (trial == Trial.RECOVERY || trial == Trial.EXTRACT || trial == Trial.DIFFERENCES
                || trial == Trial.PRICES || trial.menu()) {
            verify(new File(root, "libsignal_grove_llm.so"),
                    "7a564b499aa8e479f6283ff251dce55f79cbe494057cde3009088294d2ac40f9");
        }
        verify(model, name.equals("qwen") ? QWEN : LFM3);
        if (trial.menu()) System.out.println("menu " + name + " " + trial.hash);
        memory("baseline");
        loadLibrary();
        long engine = create(root.getAbsolutePath());
        if (engine == 0) throw new IllegalStateException("No engine");
        try {
            if (load(engine, model.getAbsolutePath(), 4096, 4, 1L) != 0)
                throw new IllegalStateException("Model load failed");
            memory("loaded");
            if (!journal.createNewFile()) throw new IllegalStateException("Journal already exists");
            try (FileOutputStream stream = new FileOutputStream(journal);
                 BufferedReader input = new BufferedReader(new InputStreamReader(
                         new FileInputStream(packet), StandardCharsets.UTF_8))) {
                String scope = trial == Trial.LABELLED ? "unpaired_smoke" : "selection_only";
                if (trial == Trial.RECOVERY) scope = "review_recovery";
                if (trial == Trial.EXTRACT || trial == Trial.CONTROL) scope = "fields_and_receipt";
                if (trial == Trial.STRUCTURED) scope = "structured_fields_and_receipt";
                if (trial == Trial.CHECKLIST) scope = "checklist_fields_and_receipt";
                if (trial == Trial.RECEIPTS) scope = "closed_gateway_receipts";
                if (trial == Trial.FORMS) scope = "unseen_forms";
                if (trial == Trial.PATH) scope = "form_path_replay";
                if (trial == Trial.PRICES) scope = "calculator_assisted_price_only";
                if (trial == Trial.DIFFERENCES) scope = "field_differences";
                if (trial.menu()) scope = trial == Trial.MENU ? "menu_direct" : "menu_reverse";
                JSONObject header = new JSONObject().put("schema", trial.schema)
                        .put("scope", scope).put("suite_sha256", trial.hash);
                if (trial.menu()) header.put("model", name).put("model_sha256", name.equals("qwen") ? QWEN : LFM3);
                record(stream, header);
                for (int number = 1; number <= trial.count; number++) {
                    JSONObject row = answer(engine, new JSONObject(input.readLine()), number);
                    record(stream, row);
                    if (number == 1 || number % 5 == 0 || number == trial.count) memory("question_" + number);
                    System.out.println(number + " " + row.getString("status") + " " + row.getLong("latency_ms"));
                }
                if (input.readLine() != null) throw new IllegalStateException("Unexpected extra prompt");
            }
        } finally {
            dispose(engine);
            memory("disposed");
        }
    }

    public static void main(String[] args) throws Exception {
        boolean accelerated = args.length == 3 && "--phone-dot".equals(args[2]);
        boolean phone = accelerated || (args.length == 3 && "--phone".equals(args[2]));
        boolean target = phone ? "arm64-v8a".equals(Build.SUPPORTED_ABIS[0])
                : Build.HARDWARE.startsWith("ranchu") && "x86_64".equals(Build.SUPPORTED_ABIS[0]);
        if (!target || args.length < 1 || (!phone && args.length > 2)
                || !(args[0].equals("lfm3") || args[0].equals("qwen")))
            throw new IllegalArgumentException("Unexpected lab arguments or Android ABI");
        if (phone && "--check-stop".equals(args[1])) {
            // Exercise the host's process identity check and stop path before loading any weights.
            new NativeLlmBindings(Trial.LABELLED, true, accelerated).loadLibrary();
            System.out.println("stop check ready");
            Thread.sleep(45000);
            throw new IllegalStateException("Host did not stop the test process");
        }
        String option = args.length == 1 ? "" : args[1];
        if (phone && "--catalogue".equals(option)) option = "";
        else if (args.length > 1 && option.isEmpty()) throw new IllegalArgumentException("Missing lab packet");
        for (Trial trial : Trial.values()) {
            if (trial.option.equals(option)) {
                if ((trial == Trial.RECOVERY || trial == Trial.EXTRACT
                        || trial == Trial.DIFFERENCES || trial == Trial.PRICES || trial.menu()
                        || trial == Trial.CONTROL || trial.usesSchema())
                        && (phone || Build.VERSION.SDK_INT != 26 || android.os.Process.myUid() != 2000))
                    throw new IllegalArgumentException("Disposable API 26 emulator only");
                new NativeLlmBindings(trial, phone, accelerated).run(args[0]);
                return;
            }
        }
        throw new IllegalArgumentException("Unknown lab packet");
    }
}
