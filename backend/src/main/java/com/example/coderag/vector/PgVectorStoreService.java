package com.example.coderag.vector;

import com.example.coderag.dto.SearchResultDto;
import com.example.coderag.model.CodeChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

@Service
@ConditionalOnProperty(name = "app.vector-store.provider", havingValue = "pgvector")
public class PgVectorStoreService implements VectorStoreService {

    private static final Logger log = LoggerFactory.getLogger(PgVectorStoreService.class);

    private static final String UPSERT_SQL =
            "UPDATE code_chunks SET embedding = CAST(? AS vector) WHERE id = ?";

    private static final String DELETE_BY_REPO_SQL =
            "UPDATE code_chunks SET embedding = NULL WHERE repository_id = ?";

    private static final String SEARCH_SQL = """
            SELECT id,
                   repository_id,
                   repository_file_id,
                   file_path,
                   start_line,
                   end_line,
                   chunk_index,
                   commit_sha,
                   content,
                   (1 - (embedding <=> CAST(? AS vector))) AS score
            FROM code_chunks
            WHERE repository_id = ?
              AND embedding IS NOT NULL
            ORDER BY embedding <=> CAST(? AS vector)
            LIMIT ?
            """;

    private static final String COUNT_SQL =
            "SELECT COUNT(*) FROM code_chunks WHERE repository_id = ? AND embedding IS NOT NULL";

    private final JdbcTemplate jdbcTemplate;

    public PgVectorStoreService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        log.info("Initialized PgVectorStoreService (PostgreSQL pgvector backend)");
    }

    @Override
    public void ensureCollectionExists() {
        // Managed by Flyway migration V7__init_pgvector.sql (pgvector extension + embedding column + HNSW index).
    }

    @Override
    public void upsert(CodeChunk chunk, float[] vector) {
        if (chunk == null || chunk.getId() == null || vector == null || vector.length == 0) {
            return;
        }
        jdbcTemplate.update(UPSERT_SQL, toVectorLiteral(vector), chunk.getId());
    }

    @Override
    public void upsertBatch(List<CodeChunk> chunks, List<float[]> vectors) {
        if (chunks == null || chunks.isEmpty() || vectors == null || vectors.isEmpty()) {
            return;
        }
        int size = Math.min(chunks.size(), vectors.size());
        List<Object[]> batchArgs = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            CodeChunk chunk = chunks.get(i);
            float[] vector = vectors.get(i);
            if (chunk != null && chunk.getId() != null && vector != null && vector.length > 0) {
                batchArgs.add(new Object[]{toVectorLiteral(vector), chunk.getId()});
            }
        }
        if (!batchArgs.isEmpty()) {
            jdbcTemplate.batchUpdate(UPSERT_SQL, batchArgs);
        }
    }

    @Override
    public void deleteByRepositoryId(UUID repositoryId) {
        if (repositoryId == null) {
            return;
        }
        int updated = jdbcTemplate.update(DELETE_BY_REPO_SQL, repositoryId);
        log.info("Cleared pgvector embeddings for {} chunk(s) in repositoryId={}", updated, repositoryId);
    }

    @Override
    public List<SearchResultDto> search(UUID repositoryId, float[] queryVector, int topK) {
        if (repositoryId == null || queryVector == null || queryVector.length == 0) {
            return Collections.emptyList();
        }
        String vectorLiteral = toVectorLiteral(queryVector);
        int limit = Math.max(1, topK);

        return jdbcTemplate.query(
                SEARCH_SQL,
                (rs, rowNum) -> SearchResultDto.builder()
                        .id(rs.getObject("id", UUID.class))
                        .repositoryId(rs.getObject("repository_id", UUID.class))
                        .repositoryFileId(rs.getObject("repository_file_id", UUID.class))
                        .filePath(rs.getString("file_path"))
                        .startLine(rs.getInt("start_line"))
                        .endLine(rs.getInt("end_line"))
                        .chunkIndex(rs.getInt("chunk_index"))
                        .commitSha(rs.getString("commit_sha"))
                        .content(rs.getString("content"))
                        .score(rs.getDouble("score"))
                        .build(),
                vectorLiteral,
                repositoryId,
                vectorLiteral,
                limit
        );
    }

    @Override
    public long countByRepositoryId(UUID repositoryId) {
        if (repositoryId == null) {
            return 0L;
        }
        Long count = jdbcTemplate.queryForObject(COUNT_SQL, Long.class, repositoryId);
        return count != null ? count : 0L;
    }

    static String toVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 10 + 2);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            float val = vector[i];
            sb.append(Float.isFinite(val) ? val : 0.0f);
        }
        sb.append(']');
        return sb.toString();
    }
}
