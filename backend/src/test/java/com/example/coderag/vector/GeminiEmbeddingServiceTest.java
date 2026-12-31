package com.example.coderag.vector;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class GeminiEmbeddingServiceTest {

    private MockRestServiceServer mockServer;
    private GeminiEmbeddingService embeddingService;

    @BeforeEach
    void setUp() {
        RestClient.Builder restClientBuilder = RestClient.builder()
                .baseUrl("https://generativelanguage.googleapis.com");
        mockServer = MockRestServiceServer.bindTo(restClientBuilder).build();
        RestClient restClient = restClientBuilder.build();

        embeddingService = new GeminiEmbeddingService(
                "test-api-key",
                "gemini-embedding-001",
                "https://generativelanguage.googleapis.com",
                restClient
        );
    }

    @Test
    void embed_ShouldSendApiKeyInHeader_AndReturnVector() {
        String responseJson = """
                {
                  "embedding": {
                    "values": [0.12, -0.34, 0.56, 0.78]
                  }
                }
                """;

        mockServer.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-embedding-001:embedContent"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "test-api-key"))
                .andRespond(withSuccess(responseJson, MediaType.APPLICATION_JSON));

        float[] vector = embeddingService.embed("function hello() { return 'world'; }");

        assertNotNull(vector);
        assertEquals(4, vector.length);
        assertEquals(0.12f, vector[0], 0.001f);
        assertEquals(-0.34f, vector[1], 0.001f);
        mockServer.verify();
    }

    @Test
    void embedBatch_ShouldUseBatchEndpoint_AndRetryFailedBatchHonoringRetryAfter() {
        HttpHeaders retryHeaders = new HttpHeaders();
        retryHeaders.add(HttpHeaders.RETRY_AFTER, "1");

        String okResponse = """
                {
                  "embeddings": [
                    { "values": [0.1, 0.2] },
                    { "values": [0.3, 0.4] }
                  ]
                }
                """;

        mockServer.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-embedding-001:batchEmbedContents"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "test-api-key"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).headers(retryHeaders));

        mockServer.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-embedding-001:batchEmbedContents"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "test-api-key"))
                .andRespond(withSuccess(okResponse, MediaType.APPLICATION_JSON));

        List<float[]> vectors = embeddingService.embedBatch(List.of("chunk one", "chunk two"));

        assertEquals(2, vectors.size());
        assertEquals(0.1f, vectors.get(0)[0], 0.001f);
        assertEquals(0.4f, vectors.get(1)[1], 0.001f);
        mockServer.verify();
    }

    @Test
    void resolveRetryAfterMs_ShouldParseSecondsAndClamp() {
        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.RETRY_AFTER, "5");
        assertEquals(5000L, GeminiEmbeddingService.resolveRetryAfterMs(headers, 1500L));

        HttpHeaders hugeHeaders = new HttpHeaders();
        hugeHeaders.add(HttpHeaders.RETRY_AFTER, "999");
        assertEquals(30_000L, GeminiEmbeddingService.resolveRetryAfterMs(hugeHeaders, 1500L));
    }

    @Test
    void embed_ShouldFailFast_WhenAuthFailsWith401() {
        mockServer.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-embedding-001:embedContent"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "test-api-key"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED).body("{\"error\": \"API key invalid\"}"));

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                embeddingService.embed("some code")
        );

        assertTrue(ex.getMessage().contains("GEMINI_API_KEY"));
        mockServer.verify();
    }

    @Test
    void embed_ShouldFailFast_WhenApiKeyNotConfigured() {
        GeminiEmbeddingService unconfiguredService = new GeminiEmbeddingService(
                "",
                "gemini-embedding-001",
                "https://generativelanguage.googleapis.com"
        );

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                unconfiguredService.embed("code")
        );
        assertTrue(ex.getMessage().contains("GEMINI_API_KEY is not configured"));
    }
}
