package com.example.coderag.vector;

import com.example.coderag.dto.SearchResultDto;
import com.example.coderag.exception.GeminiQuotaExceededException;
import com.example.coderag.exception.RateLimitException;
import com.example.coderag.model.AuthProvider;
import com.example.coderag.model.CodeChunk;
import com.example.coderag.model.GitHubRepository;
import com.example.coderag.model.RepositoryFile;
import com.example.coderag.model.User;
import com.example.coderag.ratelimit.GeminiQuotaManager;
import com.example.coderag.ratelimit.RateLimiterService;
import com.example.coderag.repository.CodeChunkRepository;
import com.example.coderag.repository.CodeChunkSearchProjection;
import com.example.coderag.repository.GitHubRepositoryRepository;
import com.example.coderag.repository.RepositoryFileRepository;
import com.example.coderag.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "app.vector-store.provider=pgvector",
        "app.rate-limit.store=postgres",
        "app.cookie.secure=false",
        "app.gemini.api-key=test-key"
})
@Testcontainers(disabledWithoutDocker = true)
class PgVectorStoreServiceIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")
    )
            .withDatabaseName("coderag")
            .withUsername("postgres")
            .withPassword("postgres");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private PgVectorStoreService pgVectorStoreService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private GitHubRepositoryRepository repositoryRepository;

    @Autowired
    private RepositoryFileRepository repositoryFileRepository;

    @Autowired
    private CodeChunkRepository codeChunkRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void flywayV1ThroughV9_ShouldApply_AndPgVectorAndTsvectorSearchShouldRankCorrectly() {
        Integer migrationCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE success = true", Integer.class
        );
        assertTrue(migrationCount != null && migrationCount >= 9, "Expected Flyway V1-V9 applied, got: " + migrationCount);

        User user = userRepository.save(User.builder()
                .email("pgvec-" + UUID.randomUUID() + "@example.com")
                .authProvider(AuthProvider.LOCAL)
                .passwordHash("hashed")
                .build());

        GitHubRepository repo = repositoryRepository.save(GitHubRepository.builder()
                .owner("acme")
                .name("demo")
                .fullName("acme/demo")
                .defaultBranch("main")
                .latestCommitSha("abc123")
                .url("https://github.com/acme/demo")
                .sizeKb(10L)
                .ownerId(user.getId())
                .build());

        // Enforce unique (owner_id, full_name) constraint under concurrent imports
        assertThrows(DataIntegrityViolationException.class, () ->
                repositoryRepository.saveAndFlush(GitHubRepository.builder()
                        .owner("acme")
                        .name("demo")
                        .fullName("acme/demo")
                        .defaultBranch("main")
                        .latestCommitSha("def456")
                        .url("https://github.com/acme/demo")
                        .sizeKb(10L)
                        .ownerId(user.getId())
                        .build())
        );

        RepositoryFile file = repositoryFileRepository.save(RepositoryFile.builder()
                .repositoryId(repo.getId())
                .filePath("src/AuthService.java")
                .language("java")
                .sizeBytes(120L)
                .skipped(false)
                .build());

        CodeChunk chunkAuth = codeChunkRepository.save(CodeChunk.builder()
                .repositoryId(repo.getId())
                .repositoryFileId(file.getId())
                .filePath("src/AuthService.java")
                .startLine(1)
                .endLine(10)
                .chunkIndex(0)
                .commitSha("abc123")
                .content("public class AuthService { void verifyJwtToken() {} }")
                .build());

        CodeChunk chunkOther = codeChunkRepository.save(CodeChunk.builder()
                .repositoryId(repo.getId())
                .repositoryFileId(file.getId())
                .filePath("src/MathUtil.java")
                .startLine(1)
                .endLine(5)
                .chunkIndex(1)
                .commitSha("abc123")
                .content("public class MathUtil { int add(int a, int b) { return a + b; } }")
                .build());

        float[] authVec = unitVectorAt(0);
        float[] otherVec = unitVectorAt(1);
        pgVectorStoreService.upsertBatch(List.of(chunkAuth, chunkOther), List.of(authVec, otherVec));

        assertEquals(2L, pgVectorStoreService.countByRepositoryId(repo.getId()));

        List<SearchResultDto> vecResults = pgVectorStoreService.search(repo.getId(), unitVectorAt(0), 2);
        assertEquals(2, vecResults.size());
        assertEquals(chunkAuth.getId(), vecResults.get(0).getId());
        assertTrue(vecResults.get(0).getScore() > vecResults.get(1).getScore());

        // tsvector keyword search
        List<CodeChunkSearchProjection> kwResults = codeChunkRepository.searchByKeyword(repo.getId(), "verifyJwtToken", 5);
        assertFalse(kwResults.isEmpty());
        assertEquals("src/AuthService.java", kwResults.get(0).getFilePath());

        // delete clears embeddings only (keeps chunk rows)
        pgVectorStoreService.deleteByRepositoryId(repo.getId());
        assertEquals(0L, pgVectorStoreService.countByRepositoryId(repo.getId()));
        assertEquals(2L, codeChunkRepository.countByRepositoryId(repo.getId()));
    }

    @Test
    void postgresRateLimiterAndGeminiQuota_ShouldBeAtomicAndEnforceLimits() {
        RateLimiterService limiter = new RateLimiterService(2, 2, 2, 2, 2, "postgres", jdbcTemplate);
        limiter.reset();
        UUID userId = UUID.randomUUID();
        limiter.checkRateLimit(userId, RateLimiterService.ActionType.IMPORT);
        limiter.checkRateLimit(userId, RateLimiterService.ActionType.IMPORT);
        assertThrows(RateLimitException.class, () -> limiter.checkRateLimit(userId, RateLimiterService.ActionType.IMPORT));

        GeminiQuotaManager quota = new GeminiQuotaManager(2, true, "postgres", jdbcTemplate);
        quota.reset();
        quota.acquireQuota();
        quota.acquireQuota();
        assertEquals(2L, quota.getUsageToday());
        assertThrows(GeminiQuotaExceededException.class, quota::acquireQuota);
    }

    private static float[] unitVectorAt(int index) {
        float[] v = new float[768];
        v[index] = 1.0f;
        return v;
    }
}
