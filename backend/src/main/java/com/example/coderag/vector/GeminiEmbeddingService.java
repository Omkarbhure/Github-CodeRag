package com.example.coderag.vector;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Service
public class GeminiEmbeddingService implements EmbeddingService {

    private static final Logger log = LoggerFactory.getLogger(GeminiEmbeddingService.class);

    public static final int MAX_BATCH_SIZE = 50; // Safely below Gemini batchEmbedContents limit of 100
    public static final int EMBEDDING_DIMENSION = 768;
    private static final long MAX_RETRY_AFTER_MS = 30_000L;

    private final String apiKey;
    private final String model;
    private final String baseUrl;
    private final RestClient restClient;
    private final com.example.coderag.ratelimit.GeminiQuotaManager quotaManager;

    @Autowired
    public GeminiEmbeddingService(
            @Value("${app.gemini.api-key:}") String apiKey,
            @Value("${app.gemini.embedding-model:gemini-embedding-001}") String model,
            @Value("${app.gemini.base-url:https://generativelanguage.googleapis.com}") String baseUrl,
            @Autowired(required = false) com.example.coderag.ratelimit.GeminiQuotaManager quotaManager
    ) {
        this.apiKey = apiKey;
        this.model = model;
        this.baseUrl = baseUrl;
        this.quotaManager = quotaManager;

        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(10));
        requestFactory.setReadTimeout(Duration.ofSeconds(30));

        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    public GeminiEmbeddingService(String apiKey, String model, String baseUrl) {
        this(apiKey, model, baseUrl, (com.example.coderag.ratelimit.GeminiQuotaManager) null);
    }

    public GeminiEmbeddingService(String apiKey, String model, String baseUrl, RestClient restClient) {
        this(apiKey, model, baseUrl, restClient, null);
    }

    public GeminiEmbeddingService(String apiKey, String model, String baseUrl, RestClient restClient, com.example.coderag.ratelimit.GeminiQuotaManager quotaManager) {
        this.apiKey = apiKey;
        this.model = model;
        this.baseUrl = baseUrl;
        this.restClient = restClient;
        this.quotaManager = quotaManager;
    }

    @Override
    public float[] embed(String text) {
        if (text == null || text.isBlank()) {
            return new float[EMBEDDING_DIMENSION];
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("GEMINI_API_KEY is not configured. Please set GEMINI_API_KEY environment variable.");
        }
        if (quotaManager != null) {
            quotaManager.acquireQuota();
        }

        String fullModelPath = model.startsWith("models/") ? model : "models/" + model;
        GeminiEmbedRequest request = new GeminiEmbedRequest(
                fullModelPath,
                new Content(List.of(new Part(text))),
                EMBEDDING_DIMENSION
        );

        int maxRetries = 6;
        int attempt = 0;
        long backoffMs = 1500;

        while (true) {
            try {
                attempt++;
                GeminiEmbedResponse response = restClient.post()
                        .uri(uriBuilder -> uriBuilder
                                .path("/v1beta/models/{model}:embedContent")
                                .build(stripModelsPrefix(model)))
                        .header("x-goog-api-key", apiKey)
                        .body(request)
                        .retrieve()
                        .body(GeminiEmbedResponse.class);

                if (response == null || response.embedding() == null || response.embedding().values() == null) {
                    throw new RuntimeException("Empty or invalid embedding response from Gemini API");
                }
                return toFloatArray(response.embedding().values());

            } catch (HttpClientErrorException e) {
                HttpStatusCode status = e.getStatusCode();
                if (status.value() == 401 || status.value() == 403) {
                    log.error("Gemini API authentication failed ({}): Please check your GEMINI_API_KEY.", status);
                    throw new IllegalStateException("Gemini API authentication failed (" + status.value() + "). Please check your GEMINI_API_KEY configuration.", e);
                }
                if (status.value() == 429) {
                    if (attempt <= maxRetries) {
                        long waitMs = resolveRetryAfterMs(e.getResponseHeaders(), backoffMs);
                        log.warn("Gemini API rate limit (429). Retrying in {}ms (attempt {}/{})", waitMs, attempt, maxRetries);
                        sleepQuietly(waitMs);
                        backoffMs = Math.min(backoffMs * 2, MAX_RETRY_AFTER_MS);
                        continue;
                    }
                    throw new RuntimeException("Gemini API rate limit exceeded after " + maxRetries + " retries.", e);
                }
                log.error("Gemini API client error: {} - {}", status, e.getResponseBodyAsString());
                throw new RuntimeException("Gemini API client error (" + status.value() + "): " + e.getMessage(), e);

            } catch (HttpServerErrorException e) {
                if (attempt <= maxRetries) {
                    long waitMs = resolveRetryAfterMs(e.getResponseHeaders(), backoffMs);
                    log.warn("Gemini API server error ({}). Retrying in {}ms (attempt {}/{})", e.getStatusCode(), waitMs, attempt, maxRetries);
                    sleepQuietly(waitMs);
                    backoffMs = Math.min(backoffMs * 2, MAX_RETRY_AFTER_MS);
                    continue;
                }
                throw new RuntimeException("Gemini API server error (" + e.getStatusCode() + "): " + e.getMessage(), e);

            } catch (Exception e) {
                if (e instanceof IllegalStateException || (e.getMessage() != null && e.getMessage().contains("GEMINI_API_KEY"))) {
                    throw e;
                }
                log.error("Failed to generate embedding with Gemini: {}", e.getMessage(), e);
                throw new RuntimeException("Failed to generate embedding: " + e.getMessage(), e);
            }
        }
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return Collections.emptyList();
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("GEMINI_API_KEY is not configured. Please set GEMINI_API_KEY environment variable.");
        }

        List<float[]> allResults = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size(); start += MAX_BATCH_SIZE) {
            int end = Math.min(start + MAX_BATCH_SIZE, texts.size());
            List<String> slice = texts.subList(start, end);
            allResults.addAll(embedSingleBatchWithRetry(slice));
        }
        return allResults;
    }

    private List<float[]> embedSingleBatchWithRetry(List<String> batchTexts) {
        // Record zero vectors locally for blank entries without wasting API slots
        List<Integer> nonBlankIndices = new ArrayList<>();
        List<GeminiEmbedRequest> requests = new ArrayList<>();
        String fullModelPath = model.startsWith("models/") ? model : "models/" + model;

        for (int i = 0; i < batchTexts.size(); i++) {
            String text = batchTexts.get(i);
            if (text != null && !text.isBlank()) {
                nonBlankIndices.add(i);
                requests.add(new GeminiEmbedRequest(fullModelPath, new Content(List.of(new Part(text))), EMBEDDING_DIMENSION));
            }
        }

        List<float[]> output = new ArrayList<>(Collections.nCopies(batchTexts.size(), null));
        for (int i = 0; i < batchTexts.size(); i++) {
            if (batchTexts.get(i) == null || batchTexts.get(i).isBlank()) {
                output.set(i, new float[EMBEDDING_DIMENSION]);
            }
        }
        if (requests.isEmpty()) {
            return output;
        }

        if (quotaManager != null) {
            quotaManager.acquireQuota();
        }

        GeminiBatchEmbedRequest batchRequest = new GeminiBatchEmbedRequest(requests);
        int maxRetries = 4;
        int attempt = 0;
        long backoffMs = 1500;

        while (true) {
            try {
                attempt++;
                GeminiBatchEmbedResponse response = restClient.post()
                        .uri(uriBuilder -> uriBuilder
                                .path("/v1beta/models/{model}:batchEmbedContents")
                                .build(stripModelsPrefix(model)))
                        .header("x-goog-api-key", apiKey)
                        .body(batchRequest)
                        .retrieve()
                        .body(GeminiBatchEmbedResponse.class);

                if (response == null || response.embeddings() == null || response.embeddings().size() != requests.size()) {
                    throw new RuntimeException("Invalid batch embedding response from Gemini API (expected " + requests.size() + " vectors)");
                }
                for (int i = 0; i < nonBlankIndices.size(); i++) {
                    EmbeddingData data = response.embeddings().get(i);
                    if (data == null || data.values() == null) {
                        throw new RuntimeException("Missing embedding vector at batch index " + i);
                    }
                    output.set(nonBlankIndices.get(i), toFloatArray(data.values()));
                }
                return output;

            } catch (HttpClientErrorException e) {
                HttpStatusCode status = e.getStatusCode();
                if (status.value() == 401 || status.value() == 403) {
                    throw new IllegalStateException("Gemini API authentication failed (" + status.value() + "). Please check your GEMINI_API_KEY configuration.", e);
                }
                if (status.value() == 429 && attempt <= maxRetries) {
                    long waitMs = resolveRetryAfterMs(e.getResponseHeaders(), backoffMs);
                    log.warn("Gemini batchEmbedContents 429 for batch of {}. Retrying only failed batch in {}ms (attempt {}/{})",
                            requests.size(), waitMs, attempt, maxRetries);
                    sleepQuietly(waitMs);
                    backoffMs = Math.min(backoffMs * 2, MAX_RETRY_AFTER_MS);
                    continue;
                }
                throw new RuntimeException("Gemini batch embedding client error (" + status.value() + "): " + e.getMessage(), e);

            } catch (HttpServerErrorException e) {
                if (attempt <= maxRetries) {
                    long waitMs = resolveRetryAfterMs(e.getResponseHeaders(), backoffMs);
                    log.warn("Gemini batchEmbedContents server error ({}). Retrying only failed batch in {}ms (attempt {}/{})",
                            e.getStatusCode(), waitMs, attempt, maxRetries);
                    sleepQuietly(waitMs);
                    backoffMs = Math.min(backoffMs * 2, MAX_RETRY_AFTER_MS);
                    continue;
                }
                throw new RuntimeException("Gemini batch embedding server error (" + e.getStatusCode() + "): " + e.getMessage(), e);
            }
        }
    }

    static long resolveRetryAfterMs(HttpHeaders headers, long fallbackMs) {
        if (headers != null) {
            String retryAfter = headers.getFirst(HttpHeaders.RETRY_AFTER);
            if (retryAfter != null && !retryAfter.isBlank()) {
                try {
                    long seconds = Long.parseLong(retryAfter.trim());
                    if (seconds > 0) {
                        return Math.min(seconds * 1000L, MAX_RETRY_AFTER_MS);
                    }
                } catch (NumberFormatException ignored) {
                    // Fall back to exponential backoff when Retry-After is non-numeric HTTP-date
                }
            }
        }
        return Math.min(fallbackMs, MAX_RETRY_AFTER_MS);
    }

    private static String stripModelsPrefix(String modelName) {
        return modelName != null && modelName.startsWith("models/") ? modelName.substring("models/".length()) : modelName;
    }

    private static float[] toFloatArray(List<Float> values) {
        float[] vector = new float[values.size()];
        for (int i = 0; i < values.size(); i++) {
            vector[i] = values.get(i);
        }
        return vector;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted during Gemini backoff", ie);
        }
    }

    public record GeminiBatchEmbedRequest(
            @JsonProperty("requests") List<GeminiEmbedRequest> requests
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record GeminiBatchEmbedResponse(
            @JsonProperty("embeddings") List<EmbeddingData> embeddings
    ) {}

    public record GeminiEmbedRequest(
            @JsonProperty("model") String model,
            @JsonProperty("content") Content content,
            @JsonProperty("outputDimensionality") Integer outputDimensionality
    ) {
        public GeminiEmbedRequest(String model, Content content) {
            this(model, content, EMBEDDING_DIMENSION);
        }
    }

    public record Content(
            @JsonProperty("parts") List<Part> parts
    ) {}

    public record Part(
            @JsonProperty("text") String text
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record GeminiEmbedResponse(
            @JsonProperty("embedding") EmbeddingData embedding
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EmbeddingData(
            @JsonProperty("values") List<Float> values
    ) {}
}
