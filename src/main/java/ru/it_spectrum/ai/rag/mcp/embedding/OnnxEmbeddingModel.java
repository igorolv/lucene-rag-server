package ru.it_spectrum.ai.rag.mcp.embedding;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtLoggingLevel;
import ai.onnxruntime.OrtProvider;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.observation.DefaultEmbeddingModelObservationConvention;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationContext;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationDocumentation;
import org.springframework.ai.observation.conventions.AiProvider;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * A transformer encoder run in-process by ONNX Runtime, read from a directory with
 * {@code model.onnx} and the Hugging Face {@code tokenizer.json} that belongs to it — the layout of
 * the {@code onnx/} folder of the multilingual E5 models (docs/decisions.md D11).
 *
 * <p>A text is tokenized, cut to {@code maxTokens}, run through the graph, and the token states
 * are pooled into one vector scaled to unit length: their mean under the attention mask (pooling
 * {@code mean}, as E5 is trained) or the state of the first token (pooling {@code cls}, as BGE is
 * trained). A graph that already returns one vector per text ({@code sentence_embedding}) is only
 * normalized. Weights a graph keeps in files of their own ({@code model.onnx_data}, as large exports
 * do) are read by ONNX Runtime from the same directory; every file of the directory but
 * {@value #SOURCE_FILE} and names starting with a dot is part of the model's identity.
 *
 * <p>DJL's tokenizer library would otherwise probe a cloud metadata address for telemetry and keep
 * its native library under the home directory; both are switched off or redirected before it is
 * first used, unless the operator set those properties.
 *
 * <p>It is a Spring AI {@link EmbeddingModel} (docs/decisions.md D29) and not Spring AI's
 * {@code TransformersEmbeddingModel}, for the reasons of D28. The response says which inputs were
 * cut to the input limit under {@link Embeddings#TRUNCATED}. Safe for use by several threads.
 */
public final class OnnxEmbeddingModel implements EmbeddingModel, AutoCloseable {

    public static final String MODEL_FILE = "model.onnx";
    public static final String TOKENIZER_FILE = "tokenizer.json";
    /** Where {@code rag-model fetch} records where the files came from; not part of the model. */
    public static final String SOURCE_FILE = "source.json";

    /** Texts per run of the graph; texts of similar length are run together. */
    static final int CPU_BATCH = 16;
    static final int CUDA_BATCH = 64;

    private static final Logger log = LoggerFactory.getLogger(OnnxEmbeddingModel.class);

    /**
     * Execution device selector for ONNX Runtime: {@code cpu} (default), {@code auto},
     * {@code cuda} (device 0) or {@code cuda:<id>}.
     */
    public record Device(Mode mode, int deviceId) {

        public static final String CPU_SPEC = "cpu";
        public static final Device CPU = new Device(Mode.CPU, 0);

        public enum Mode { CPU, CUDA, AUTO }

        public static Device parse(String spec) {
            if (spec == null || spec.isBlank()) {
                return CPU;
            }
            String normalized = spec.strip().toLowerCase(Locale.ROOT);
            if ("cpu".equals(normalized)) {
                return CPU;
            }
            if ("auto".equals(normalized)) {
                return new Device(Mode.AUTO, 0);
            }
            if ("cuda".equals(normalized)) {
                return new Device(Mode.CUDA, 0);
            }
            if (normalized.startsWith("cuda:")) {
                String idText = normalized.substring("cuda:".length());
                try {
                    int id = Integer.parseInt(idText);
                    if (id >= 0) {
                        return new Device(Mode.CUDA, id);
                    }
                } catch (NumberFormatException ignored) {
                    // handled below
                }
            }
            throw new IllegalArgumentException("Unsupported ONNX device '" + spec
                    + "': use cpu, auto, cuda or cuda:<id>");
        }
    }

    private final OrtEnvironment environment;
    private final OrtSession session;
    private final HuggingFaceTokenizer tokenizer;
    private final Set<String> inputs;
    private final String output;
    private final ModelInfo info;
    private final String name;
    private final ObservationRegistry observations;
    private final boolean cls;
    private final int batchSize;

    private static final DefaultEmbeddingModelObservationConvention CONVENTION =
            new DefaultEmbeddingModelObservationConvention();

    private OnnxEmbeddingModel(OrtEnvironment environment, OrtSession session, HuggingFaceTokenizer tokenizer,
                         String output, Map<String, String> files, String name, ObservationRegistry observations,
                         boolean cls, int batchSize) throws IOException {
        this.cls = cls;
        this.name = name;
        this.observations = observations;
        this.environment = environment;
        this.session = session;
        this.tokenizer = tokenizer;
        this.output = output;
        this.batchSize = batchSize;
        this.inputs = session.getInputNames();
        int dimension = declaredDimension(session, output);
        ModelInfo probe = new ModelInfo(ModelParameters.ONNX, dimension, files);
        this.info = dimension > 0 ? probe
                : new ModelInfo(ModelParameters.ONNX, run(List.of("probe"))[0].length, files);
    }

    /**
     * @param dir         directory with {@value #MODEL_FILE} and {@value #TOKENIZER_FILE}
     * @param maxTokens   input limit; a longer text is cut
     * @param nativeCache where DJL unpacks its native tokenizer library, unless set otherwise
     * @throws IOException when a file is missing or the model cannot be loaded
     */
    public static OnnxEmbeddingModel open(Path dir, int maxTokens, Path nativeCache) throws IOException {
        return open(dir, maxTokens, ModelParameters.MEAN, nativeCache, String.valueOf(dir.getFileName()),
                ObservationRegistry.NOOP);
    }

    /** A model with mean pooling. */
    public static OnnxEmbeddingModel open(Path dir, int maxTokens, Path nativeCache, String name,
                                          ObservationRegistry observations) throws IOException {
        return open(dir, maxTokens, ModelParameters.MEAN, nativeCache, name, observations);
    }

    /**
     * @param pooling      {@code mean} or {@code cls} (docs/decisions.md D71)
     * @param name         the model's name under {@code models}, reported as the model of each call
     * @param observations where each call is reported as a Spring AI embedding model operation
     *                     (docs/decisions.md D46); {@link ObservationRegistry#NOOP} for none
     * @throws IOException when a file is missing or the model cannot be loaded
     */
    public static OnnxEmbeddingModel open(Path dir, int maxTokens, String pooling, Path nativeCache, String name,
                                          ObservationRegistry observations) throws IOException {
        return open(dir, maxTokens, pooling, nativeCache, name, observations, Device.CPU_SPEC, null);
    }

    /**
     * Opens an ONNX model with explicit device and optional batch size settings.
     *
     * @param deviceSpec {@code cpu}, {@code auto}, {@code cuda} or {@code cuda:<id>}
     * @param batchSize  optional batch size override; {@code null} picks {@value #CPU_BATCH} on CPU
     *                   or {@value #CUDA_BATCH} on CUDA
     */
    public static OnnxEmbeddingModel open(Path dir, int maxTokens, String pooling, Path nativeCache, String name,
                                          ObservationRegistry observations, String deviceSpec,
                                          Integer batchSize) throws IOException {
        Device device = Device.parse(deviceSpec);
        Path model = dir.resolve(MODEL_FILE);
        Path tokenizerFile = dir.resolve(TOKENIZER_FILE);
        for (Path file : List.of(model, tokenizerFile)) {
            if (!Files.isRegularFile(file)) {
                throw new IOException("Model file " + file + " is missing");
            }
        }
        Map<String, String> files = new LinkedHashMap<>();
        files.put(MODEL_FILE, sha256(model));
        files.put(TOKENIZER_FILE, sha256(tokenizerFile));
        for (Path other : otherFiles(dir)) {
            files.put(other.getFileName().toString(), sha256(other));
        }
        quietDjl(nativeCache);
        HuggingFaceTokenizer tokenizer = HuggingFaceTokenizer.builder(
                        Map.of("modelMaxLength", String.valueOf(maxTokens)))
                .optTokenizerPath(tokenizerFile)
                .optAddSpecialTokens(true)
                .optTruncation(true)
                .optMaxLength(maxTokens)
                .optPadding(true)
                .build();
        OrtSession session = null;
        try {
            OrtEnvironment environment = OrtEnvironment.getEnvironment(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR,
                    "lucene-rag-server");
            SessionOpen opened = openSession(environment, model, device, name);
            session = opened.session();
            int effectiveBatch = batchSize != null ? Math.max(1, batchSize)
                    : (opened.cuda() ? CUDA_BATCH : CPU_BATCH);
            log.info("Loaded ONNX model '{}' on {} (batch={})", name,
                    opened.cuda() ? "CUDA:" + device.deviceId() : "CPU", effectiveBatch);
            Set<String> outputs = session.getOutputNames();
            String output = outputs.contains("last_hidden_state") ? "last_hidden_state"
                    : outputs.contains("sentence_embedding") ? "sentence_embedding" : outputs.iterator().next();
            Set<String> inputs = session.getInputNames();
            if (!inputs.contains("input_ids") || !inputs.contains("attention_mask")) {
                throw new IOException("The model " + model + " has inputs " + inputs
                        + "; input_ids and attention_mask are required");
            }
            return new OnnxEmbeddingModel(environment, session, tokenizer, output, files, name, observations,
                    ModelParameters.CLS.equals(pooling), effectiveBatch);
        } catch (OrtException | IOException | RuntimeException e) {
            tokenizer.close();
            if (session != null) {
                try {
                    session.close();
                } catch (OrtException ignored) {
                    // the load already failed
                }
            }
            throw e instanceof IOException io ? io
                    : new IOException("Cannot load the model " + model + ": " + e.getMessage(), e);
        }
    }

    private record SessionOpen(OrtSession session, boolean cuda) { }

    private static SessionOpen openSession(OrtEnvironment environment, Path model, Device device,
                                           String name) throws OrtException, IOException {
        EnumSet<OrtProvider> providers = OrtEnvironment.getAvailableProviders();
        boolean hasCuda = providers.contains(OrtProvider.CUDA);
        if (device.mode() == Device.Mode.CUDA) {
            if (!hasCuda) {
                throw new IOException("CUDA execution provider is not available (available: "
                        + providers + "); check CUDA/cuDNN installation or use RAG_MCP_ONNX_DEVICE=cpu");
            }
            return new SessionOpen(createSession(environment, model, true, device.deviceId()), true);
        }
        if (device.mode() == Device.Mode.AUTO && hasCuda) {
            try {
                return new SessionOpen(createSession(environment, model, true, device.deviceId()), true);
            } catch (OrtException e) {
                log.warn("CUDA initialization failed for model '{}' ({}); falling back to CPU", name, e.getMessage());
            }
        }
        return new SessionOpen(createSession(environment, model, false, 0), false);
    }

    private static OrtSession createSession(OrtEnvironment environment, Path model, boolean cuda,
                                            int deviceId) throws OrtException {
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR);
            if (cuda) {
                options.addCUDA(deviceId);
            }
            return environment.createSession(model.toString(), options);
        }
    }

    /** What was loaded: the type, the vector size and the fingerprints of the model files. */
    public ModelInfo info() {
        return info;
    }

    @Override
    public int dimensions() {
        return info.dimension();
    }

    /**
     * Each call is a Spring AI embedding model operation of the provider {@code onnx}, observed as
     * any Spring AI model's: its time, the model name and the vector size.
     *
     * @throws UncheckedIOException when the model fails to run
     */
    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        var context = EmbeddingModelObservationContext.builder()
                .embeddingRequest(new EmbeddingRequest(request.getInstructions(),
                        EmbeddingOptions.builder().model(name).dimensions(info.dimension()).build()))
                .provider(AiProvider.ONNX.value())
                .build();
        return EmbeddingModelObservationDocumentation.EMBEDDING_MODEL_OPERATION
                .observation(null, CONVENTION, () -> context, observations)
                .observe(() -> {
                    EmbeddingResponse response = run(request);
                    context.setResponse(response);
                    return response;
                });
    }

    private EmbeddingResponse run(EmbeddingRequest request) {
        final Embeddings embeddings;
        try {
            embeddings = embedTexts(request.getInstructions());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<Embedding> results = new ArrayList<>(embeddings.vectors().length);
        for (int i = 0; i < embeddings.vectors().length; i++) {
            results.add(new Embedding(embeddings.vectors()[i], i));
        }
        return new EmbeddingResponse(results, embeddings.metadata(name));
    }

    @Override
    public float[] embed(Document document) {
        return embed(getEmbeddingContent(document));
    }

    private Embeddings embedTexts(List<String> texts) throws IOException {
        float[][] vectors = new float[texts.size()][];
        boolean[] cut = new boolean[texts.size()];
        // Texts of similar length in one batch pad less.
        List<Integer> order = IntStream.range(0, texts.size()).boxed()
                .sorted(Comparator.comparingInt(i -> texts.get(i).length())).toList();
        for (int from = 0; from < order.size(); from += batchSize) {
            List<Integer> batch = order.subList(from, Math.min(order.size(), from + batchSize));
            List<String> batchTexts = new ArrayList<>(batch.size());
            batch.forEach(i -> batchTexts.add(texts.get(i)));
            Encoding[] encodings = tokenizer.batchEncode(batchTexts);
            float[][] result = run(encodings);
            for (int j = 0; j < batch.size(); j++) {
                vectors[batch.get(j)] = result[j];
                cut[batch.get(j)] = encodings[j].exceedMaxLength();
            }
        }
        return new Embeddings(vectors, cut);
    }

    private float[][] run(List<String> texts) throws IOException {
        return run(tokenizer.batchEncode(texts));
    }

    private float[][] run(Encoding[] encodings) throws IOException {
        int n = encodings.length;
        long[][] ids = new long[n][];
        long[][] mask = new long[n][];
        long[][] types = new long[n][];
        for (int i = 0; i < n; i++) {
            ids[i] = encodings[i].getIds();
            mask[i] = encodings[i].getAttentionMask();
            types[i] = encodings[i].getTypeIds();
        }
        Map<String, OnnxTensor> feed = new LinkedHashMap<>();
        try {
            feed.put("input_ids", OnnxTensor.createTensor(environment, ids));
            feed.put("attention_mask", OnnxTensor.createTensor(environment, mask));
            if (inputs.contains("token_type_ids")) {
                feed.put("token_type_ids", OnnxTensor.createTensor(environment, types));
            }
            try (OrtSession.Result result = session.run(feed, Set.of(output))) {
                OnnxValue value = result.get(output).orElseThrow(() -> new IOException("The model gave no " + output));
                Object raw = value.getValue();
                if (raw instanceof float[][][] states) {
                    return cls ? first(states) : pooled(states, mask);
                }
                if (raw instanceof float[][] pooled) {
                    for (float[] vector : pooled) {
                        normalize(vector);
                    }
                    return pooled;
                }
                throw new IOException("The model output " + output + " is not a float tensor of rank 2 or 3");
            }
        } catch (OrtException e) {
            throw new IOException("The model failed to run: " + e.getMessage(), e);
        } finally {
            feed.values().forEach(OnnxTensor::close);
        }
    }

    /** The state of the first token of each text, scaled to unit length. */
    static float[][] first(float[][][] states) {
        float[][] result = new float[states.length][];
        for (int i = 0; i < states.length; i++) {
            result[i] = states[i][0].clone();
            normalize(result[i]);
        }
        return result;
    }

    /**
     * The files of a model directory besides the graph and the tokenizer: weights the graph keeps
     * outside itself, which ONNX Runtime reads from next to it, or anything else the operator put
     * there. They are part of the model's identity.
     */
    static List<Path> otherFiles(Path dir) throws IOException {
        try (var files = Files.list(dir)) {
            return files.filter(f -> {
                String name = f.getFileName().toString();
                return Files.isRegularFile(f) && !name.startsWith(".") && !name.equals(MODEL_FILE)
                        && !name.equals(TOKENIZER_FILE) && !name.equals(SOURCE_FILE);
            }).sorted().toList();
        }
    }

    /** Mean of the token states under the attention mask, scaled to unit length. */
    static float[][] pooled(float[][][] states, long[][] mask) {
        float[][] result = new float[states.length][];
        for (int i = 0; i < states.length; i++) {
            int dimension = states[i][0].length;
            float[] sum = new float[dimension];
            int count = 0;
            for (int t = 0; t < states[i].length; t++) {
                if (mask[i][t] == 0) {
                    continue;
                }
                count++;
                for (int d = 0; d < dimension; d++) {
                    sum[d] += states[i][t][d];
                }
            }
            for (int d = 0; d < dimension; d++) {
                sum[d] /= Math.max(1, count);
            }
            normalize(sum);
            result[i] = sum;
        }
        return result;
    }

    static void normalize(float[] vector) {
        double norm = 0;
        for (float v : vector) {
            norm += (double) v * v;
        }
        norm = Math.sqrt(norm);
        if (norm > 0) {
            for (int d = 0; d < vector.length; d++) {
                vector[d] = (float) (vector[d] / norm);
            }
        }
    }

    private static int declaredDimension(OrtSession session, String output) {
        try {
            NodeInfo node = session.getOutputInfo().get(output);
            if (node != null && node.getInfo() instanceof TensorInfo tensor) {
                long[] shape = tensor.getShape();
                long last = shape.length == 0 ? -1 : shape[shape.length - 1];
                return last > 0 ? (int) last : -1;
            }
        } catch (OrtException e) {
            // fall back to a probe
        }
        return -1;
    }

    /** SHA-256 of a file, hex. */
    public static String sha256(Path file) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[1 << 20];
            for (int read; (read = in.read(buffer)) > 0; ) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /** Switches off DJL's telemetry probe and keeps its native library under the data directory. */
    private static void quietDjl(Path nativeCache) {
        setIfAbsent("OPT_OUT_TRACKING", "true");
        setIfAbsent("ai.djl.offline", "true");
        if (System.getenv("DJL_CACHE_DIR") == null && System.getenv("ENGINE_CACHE_DIR") == null) {
            setIfAbsent("DJL_CACHE_DIR", nativeCache.toString());
            setIfAbsent("ENGINE_CACHE_DIR", nativeCache.toString());
        }
    }

    private static void setIfAbsent(String property, String value) {
        if (System.getProperty(property) == null) {
            System.setProperty(property, value);
        }
    }

    @Override
    public void close() {
        tokenizer.close();
        try {
            session.close();
        } catch (OrtException e) {
            // nothing to do when closing
        }
    }
}
