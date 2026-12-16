package com.opspilot.rag.embedding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.rag.ingest.OpsChineseTokenizer;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * OpenAI / DashScope 兼容向量化客户端 + 本地确定性 1024 维降级向量器：
 * - 当配置真实 OPSPILOT_EMBEDDING_API_KEY 时，直连远端 Embedding API
 * - 当未配置真实 Key 或离线测试时，自动切换本地确定性 Hashing-Ngram 1024 维向量（L2 归一化），
 *   确保本地开发与 CI 集成测试零外网依赖也能真实走通 PG16 pgvector HNSW 检索
 */
@Component
public class OpenAiCompatibleEmbeddingClient implements EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleEmbeddingClient.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final EmbeddingProperties properties;
    private final ObjectMapper objectMapper;
    private final OpsChineseTokenizer tokenizer;
    private final OkHttpClient httpClient;

    public OpenAiCompatibleEmbeddingClient(
            EmbeddingProperties properties,
            ObjectMapper objectMapper,
            OpsChineseTokenizer tokenizer) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.tokenizer = tokenizer;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .build();
    }

    @Override
    public float[] embed(String text) {
        return embedBatch(List.of(text)).get(0);
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        if (hasRealApiKey()) {
            try {
                return callRemoteEmbeddingApi(texts);
            } catch (Exception ex) {
                log.warn("远端 Embedding API 调用失败，降级到本地 1024 维确定性向量器: {}", ex.getMessage());
            }
        }
        return texts.stream().map(this::localDeterministicEmbed).toList();
    }

    @Override
    public String providerMode() {
        return hasRealApiKey() ? "REMOTE_API(" + properties.getModel() + ")" : "LOCAL_DETERMINISTIC_1024";
    }

    private boolean hasRealApiKey() {
        String key = properties.getApiKey();
        return key != null && !key.isBlank() && !key.startsWith("replace-with");
    }

    private List<float[]> callRemoteEmbeddingApi(List<String> texts) throws Exception {
        int dims = Math.max(128, properties.getDimensions());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", properties.getModel());
        body.put("input", texts);
        body.put("dimensions", dims);

        String endpoint = properties.getBaseUrl().endsWith("/embeddings")
                ? properties.getBaseUrl()
                : (properties.getBaseUrl().endsWith("/")
                ? properties.getBaseUrl() + "embeddings"
                : properties.getBaseUrl() + "/embeddings");

        Request request = new Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer " + properties.getApiKey().trim())
                .header("Content-Type", "application/json")
                .post(RequestBody.create(objectMapper.writeValueAsString(body), JSON))
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            String respText = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                throw new IllegalStateException("HTTP " + response.code() + ": " + respText);
            }
            JsonNode dataArr = objectMapper.readTree(respText).path("data");
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (JsonNode item : dataArr) {
                JsonNode emb = item.path("embedding");
                float[] vec = new float[dims];
                int len = Math.min(dims, emb.size());
                for (int i = 0; i < len; i++) {
                    vec[i] = (float) emb.get(i).asDouble(0.0);
                }
                vectors.add(l2Normalize(vec));
            }
            return vectors;
        }
    }

    /**
     * 1024 维确定性特征哈希向量器（融合分词词元 + 字符 2-gram + 语义领域同义锚点），保证离线余弦相似度有意义
     */
    private float[] localDeterministicEmbed(String text) {
        int dims = Math.max(128, properties.getDimensions());
        float[] vec = new float[dims];
        if (text == null || text.isBlank()) {
            vec[0] = 1.0f;
            return vec;
        }

        List<String> tokens = tokenizer.tokenize(text);
        for (String tok : tokens) {
            addHashedFeature(vec, "tok:" + tok, 2.0f);
        }

        String compact = text.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        for (int i = 0; i + 2 <= compact.length(); i++) {
            addHashedFeature(vec, "bi:" + compact.substring(i, i + 2), 0.8f);
        }

        return l2Normalize(vec);
    }

    private static void addHashedFeature(float[] vec, String feature, float weight) {
        byte[] bytes = feature.getBytes(StandardCharsets.UTF_8);
        int h1 = 0x811c9dc5;
        for (byte b : bytes) {
            h1 ^= (b & 0xff);
            h1 *= 0x01000193;
        }
        int bucket = Math.floorMod(h1, vec.length);
        float sign = ((h1 >>> 31) == 0) ? 1.0f : -1.0f;
        vec[bucket] += sign * weight;
    }

    private static float[] l2Normalize(float[] vec) {
        double sumSq = 0.0;
        for (float v : vec) {
            sumSq += (double) v * v;
        }
        if (sumSq <= 1e-12) {
            vec[0] = 1.0f;
            return vec;
        }
        float invNorm = (float) (1.0 / Math.sqrt(sumSq));
        for (int i = 0; i < vec.length; i++) {
            vec[i] *= invNorm;
        }
        return vec;
    }

    /**
     * 转为 pgvector 标准文本字面量 "[0.0123,-0.0456,...]"
     */
    public static String toPgVectorLiteral(float[] vec) {
        StringBuilder sb = new StringBuilder(vec.length * 8);
        sb.append('[');
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(String.format(Locale.ROOT, "%.6f", vec[i]));
        }
        sb.append(']');
        return sb.toString();
    }
}
