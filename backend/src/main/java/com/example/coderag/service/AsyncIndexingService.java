package com.example.coderag.service;

import com.example.coderag.chunker.ChunkerService;
import com.example.coderag.exception.RepoTooLargeException;
import com.example.coderag.github.FileFilterService;
import com.example.coderag.github.GitHubConfig;
import com.example.coderag.github.ZipArchiveService;
import com.example.coderag.model.CodeChunk;
import com.example.coderag.model.GitHubRepository;
import com.example.coderag.model.IndexingJob;
import com.example.coderag.model.IndexingStatus;
import com.example.coderag.model.RepositoryFile;
import com.example.coderag.repository.CodeChunkRepository;
import com.example.coderag.repository.GitHubRepositoryRepository;
import com.example.coderag.repository.IndexingJobRepository;
import com.example.coderag.repository.RepositoryFileRepository;
import com.example.coderag.vector.EmbeddingService;
import com.example.coderag.vector.GeminiEmbeddingService;
import com.example.coderag.vector.VectorStoreService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class AsyncIndexingService {

    private static final Logger log = LoggerFactory.getLogger(AsyncIndexingService.class);

    private final GitHubRepositoryRepository repositoryRepository;
    private final IndexingJobRepository indexingJobRepository;
    private final RepositoryFileRepository repositoryFileRepository;
    private final CodeChunkRepository codeChunkRepository;
    private final ZipArchiveService zipArchiveService;
    private final FileFilterService fileFilterService;
    private final ChunkerService chunkerService;
    private final EmbeddingService embeddingService;
    private final VectorStoreService vectorStoreService;
    private final GitHubConfig gitHubConfig;
    private final TransactionTemplate transactionTemplate;

    public AsyncIndexingService(
            GitHubRepositoryRepository repositoryRepository,
            IndexingJobRepository indexingJobRepository,
            RepositoryFileRepository repositoryFileRepository,
            CodeChunkRepository codeChunkRepository,
            ZipArchiveService zipArchiveService,
            FileFilterService fileFilterService,
            ChunkerService chunkerService,
            EmbeddingService embeddingService,
            VectorStoreService vectorStoreService,
            GitHubConfig gitHubConfig,
            PlatformTransactionManager transactionManager
    ) {
        this.repositoryRepository = repositoryRepository;
        this.indexingJobRepository = indexingJobRepository;
        this.repositoryFileRepository = repositoryFileRepository;
        this.codeChunkRepository = codeChunkRepository;
        this.zipArchiveService = zipArchiveService;
        this.fileFilterService = fileFilterService;
        this.chunkerService = chunkerService;
        this.embeddingService = embeddingService;
        this.vectorStoreService = vectorStoreService;
        this.gitHubConfig = gitHubConfig;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Async("indexingTaskExecutor")
    public void processIndexingAsync(UUID repositoryId, UUID jobId, String owner, String repoName, String commitSha) {
        long startTime = System.currentTimeMillis();
        String repoIdentifier = owner + "/" + repoName;
        log.info("Starting async indexing job [{}] for repo: {} (commit: {})", jobId, repoIdentifier, commitSha);

        IndexingJob job = indexingJobRepository.findById(jobId).orElse(null);
        if (job == null) {
            log.error("Indexing job [{}] not found for repo {}. Aborting async indexing.", jobId, repoIdentifier);
            return;
        }

        try {
            // 1. Download & Extract
            job.setStatus(IndexingStatus.DOWNLOADING);
            job = indexingJobRepository.save(job);
            log.info("Job [{}]: Downloading repository {}", jobId, repoIdentifier);

            Path extractedPath = zipArchiveService.downloadAndExtractRepository(owner, repoName, commitSha, repositoryId);

            // 2. Scan & Filter + Persist source file text in Postgres (with per-file & per-user caps)
            job.setStatus(IndexingStatus.SCANNING);
            job = indexingJobRepository.save(job);
            log.info("Job [{}]: Scanning and filtering files for {}", jobId, repoIdentifier);

            List<RepositoryFile> scannedFiles = fileFilterService.scanAndFilterRepository(extractedPath, repositoryId);
            populateFileContentsWithCaps(repositoryId, extractedPath, scannedFiles);
            saveRepositoryFiles(repositoryId, scannedFiles);

            // 3. Chunk
            job.setStatus(IndexingStatus.CHUNKING);
            job = indexingJobRepository.save(job);
            log.info("Job [{}]: Chunking source code for {}", jobId, repoIdentifier);

            chunkerService.chunkRepository(repositoryId, commitSha);

            // 4. Embed & Store in Vector DB (batched, no fixed sleep)
            job.setStatus(IndexingStatus.EMBEDDING);
            job = indexingJobRepository.save(job);
            log.info("Job [{}]: Generating batched embeddings and storing vectors for {}", jobId, repoIdentifier);

            embedRepositoryChunks(repositoryId, repoIdentifier);

            // 5. Complete
            job.setStatus(IndexingStatus.COMPLETED);
            job.setCompletedAt(OffsetDateTime.now());
            job.setErrorMessage(null);
            indexingJobRepository.save(job);

            long elapsed = System.currentTimeMillis() - startTime;
            log.info("Job [{}] COMPLETED successfully for {} in {}ms", jobId, repoIdentifier, elapsed);

        } catch (RepoTooLargeException e) {
            log.warn("Job [{}] REJECTED_TOO_LARGE for {}: {}", jobId, repoIdentifier, e.getMessage());
            job.setStatus(IndexingStatus.REJECTED_TOO_LARGE);
            job.setErrorMessage(e.getMessage());
            job.setCompletedAt(OffsetDateTime.now());
            indexingJobRepository.save(job);
        } catch (Exception e) {
            log.error("Job [{}] FAILED for {}: {}", jobId, repoIdentifier, e.getMessage(), e);
            job.setStatus(IndexingStatus.FAILED);
            job.setErrorMessage(e.getMessage() != null ? e.getMessage() : "Unknown indexing error occurred");
            job.setCompletedAt(OffsetDateTime.now());
            indexingJobRepository.save(job);
        }
    }

    private void populateFileContentsWithCaps(UUID repositoryId, Path extractedPath, List<RepositoryFile> scannedFiles) {
        long maxFileBytes = gitHubConfig.getMaxDbFileBytes();
        long maxUserBytes = gitHubConfig.getMaxDbUserBytes();
        UUID ownerId = repositoryRepository.findById(repositoryId).map(GitHubRepository::getOwnerId).orElse(null);

        long usedByUserBytes = 0L;
        if (ownerId != null) {
            long totalExisting = repositoryFileRepository.sumContentSizeBytesByOwnerId(ownerId);
            long currentRepoExisting = repositoryFileRepository.findByRepositoryId(repositoryId).stream()
                    .mapToLong(f -> f.getContentSizeBytes() != null ? f.getContentSizeBytes() : 0L)
                    .sum();
            usedByUserBytes = Math.max(0L, totalExisting - currentRepoExisting);
        }

        Path normalizedRoot = extractedPath.toAbsolutePath().normalize();
        for (RepositoryFile file : scannedFiles) {
            if (Boolean.TRUE.equals(file.getSkipped())) {
                file.setContent(null);
                file.setContentSizeBytes(0L);
                continue;
            }
            if (file.getSizeBytes() == null || file.getSizeBytes() > maxFileBytes) {
                file.setContent(null);
                file.setContentSizeBytes(0L);
                continue;
            }
            Path resolved = normalizedRoot.resolve(file.getFilePath()).normalize();
            if (!resolved.startsWith(normalizedRoot) || !Files.isRegularFile(resolved)) {
                file.setContent(null);
                file.setContentSizeBytes(0L);
                continue;
            }
            try {
                String text = Files.readString(resolved, StandardCharsets.UTF_8);
                long byteLen = text.getBytes(StandardCharsets.UTF_8).length;
                if (byteLen > maxFileBytes || usedByUserBytes + byteLen > maxUserBytes) {
                    log.debug("Skipping DB content storage for {} (fileBytes={}, userUsed={}, maxUser={})",
                            file.getFilePath(), byteLen, usedByUserBytes, maxUserBytes);
                    file.setContent(null);
                    file.setContentSizeBytes(0L);
                    continue;
                }
                file.setContent(text);
                file.setContentSizeBytes(byteLen);
                usedByUserBytes += byteLen;
            } catch (Exception ex) {
                log.debug("Could not read UTF-8 content for DB persistence ({}): {}", file.getFilePath(), ex.getMessage());
                file.setContent(null);
                file.setContentSizeBytes(0L);
            }
        }
    }

    private void embedRepositoryChunks(UUID repositoryId, String repoIdentifier) {
        List<CodeChunk> chunks = codeChunkRepository.findByRepositoryId(repositoryId, Pageable.unpaged()).getContent();
        int total = chunks.size();
        log.info("Embedding {} chunks in batches for repository: {}", total, repoIdentifier);

        // Clear previous vectors for this repository
        vectorStoreService.deleteByRepositoryId(repositoryId);

        if (total == 0) {
            log.info("No indexable code chunks found for {} (empty or binary-only repo); skipping embedding.", repoIdentifier);
            return;
        }

        int batchSize = GeminiEmbeddingService.MAX_BATCH_SIZE;
        for (int start = 0; start < total; start += batchSize) {
            int end = Math.min(start + batchSize, total);
            List<CodeChunk> batchChunks = chunks.subList(start, end);
            List<String> batchTexts = new ArrayList<>(batchChunks.size());
            for (CodeChunk chunk : batchChunks) {
                batchTexts.add(chunk.getContent());
            }

            List<float[]> batchVectors = embeddingService.embedBatch(batchTexts);
            vectorStoreService.upsertBatch(batchChunks, batchVectors);
            log.info("Embedded & stored {}/{} chunks for repo {}", end, total, repoIdentifier);
        }
    }

    public void saveRepositoryFiles(UUID repositoryId, List<RepositoryFile> files) {
        transactionTemplate.executeWithoutResult(status -> {
            repositoryFileRepository.deleteByRepositoryId(repositoryId);
            repositoryFileRepository.saveAll(files);
        });
    }
}
