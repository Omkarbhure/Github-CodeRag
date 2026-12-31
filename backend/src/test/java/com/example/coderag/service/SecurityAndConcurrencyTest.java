package com.example.coderag.service;

import com.example.coderag.chat.AnswerGenerationService;
import com.example.coderag.chat.ChatService;
import com.example.coderag.chat.ContextBuilder;
import com.example.coderag.dto.ImportRepositoryRequest;
import com.example.coderag.dto.RepositorySummaryDto;
import com.example.coderag.exception.ConflictException;
import com.example.coderag.exception.GitHubApiException;
import com.example.coderag.exception.ResourceNotFoundException;
import com.example.coderag.github.GitHubApiClient;
import com.example.coderag.github.GitHubConfig;
import com.example.coderag.model.Conversation;
import com.example.coderag.model.GitHubRepository;
import com.example.coderag.model.IndexingJob;
import com.example.coderag.model.IndexingStatus;
import com.example.coderag.repository.CodeChunkRepository;
import com.example.coderag.repository.ConversationRepository;
import com.example.coderag.repository.GitHubRepositoryRepository;
import com.example.coderag.repository.IndexingJobRepository;
import com.example.coderag.repository.MessageRepository;
import com.example.coderag.repository.RepositoryFileRepository;
import com.example.coderag.vector.VectorStoreService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SecurityAndConcurrencyTest {

    private GitHubRepositoryRepository repositoryRepository;
    private IndexingJobRepository indexingJobRepository;
    private RepositoryFileRepository repositoryFileRepository;
    private CodeChunkRepository codeChunkRepository;
    private GitHubApiClient gitHubApiClient;
    private AsyncIndexingService asyncIndexingService;
    private VectorStoreService vectorStoreService;
    private HybridSearchService hybridSearchService;
    private RepositoryService repositoryService;

    @BeforeEach
    void setUp() {
        repositoryRepository = Mockito.mock(GitHubRepositoryRepository.class);
        indexingJobRepository = Mockito.mock(IndexingJobRepository.class);
        repositoryFileRepository = Mockito.mock(RepositoryFileRepository.class);
        codeChunkRepository = Mockito.mock(CodeChunkRepository.class);
        gitHubApiClient = Mockito.mock(GitHubApiClient.class);
        asyncIndexingService = Mockito.mock(AsyncIndexingService.class);
        vectorStoreService = Mockito.mock(VectorStoreService.class);
        hybridSearchService = Mockito.mock(HybridSearchService.class);

        GitHubConfig config = new GitHubConfig();
        ReflectionTestUtils.setField(config, "maxRepoSizeMb", 20L);
        ReflectionTestUtils.setField(config, "repoBasePath", "./data/repos");

        repositoryService = new RepositoryService(
                repositoryRepository,
                indexingJobRepository,
                repositoryFileRepository,
                codeChunkRepository,
                gitHubApiClient,
                asyncIndexingService,
                vectorStoreService,
                hybridSearchService,
                config
        );
    }

    @Test
    void importRepository_ShouldReturnActiveJob_WhenDuplicateImportArrivesConcurrently() {
        UUID userId = UUID.randomUUID();
        UUID repoId = UUID.randomUUID();
        GitHubRepository repo = GitHubRepository.builder().id(repoId).owner("octocat").name("Hello-World").fullName("octocat/Hello-World").latestCommitSha("sha1").url("https://github.com/octocat/Hello-World").sizeKb(5L).ownerId(userId).build();
        IndexingJob activeJob = IndexingJob.builder().id(UUID.randomUUID()).repositoryId(repoId).status(IndexingStatus.EMBEDDING).build();

        when(gitHubApiClient.parseUrl(anyString())).thenReturn(new GitHubApiClient.ParsedRepoUrl("octocat", "Hello-World", "octocat/Hello-World"));
        when(gitHubApiClient.getRepoMetadata("octocat", "Hello-World")).thenReturn(new GitHubApiClient.GitHubRepoMetadata("octocat", "Hello-World", "octocat/Hello-World", "main", 5L, false, "https://github.com/octocat/Hello-World"));
        when(gitHubApiClient.getLatestCommitSha("octocat", "Hello-World", "main")).thenReturn("sha1");
        when(repositoryRepository.findByOwnerIdAndFullName(userId, "octocat/Hello-World"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(repo));
        when(repositoryRepository.save(any())).thenThrow(new DataIntegrityViolationException("unique constraint"));
        when(indexingJobRepository.findTopByRepositoryIdOrderByStartedAtDesc(repoId)).thenReturn(Optional.of(activeJob));

        RepositorySummaryDto res = repositoryService.importRepository(userId, new ImportRepositoryRequest("https://github.com/octocat/Hello-World"));

        assertEquals(IndexingStatus.EMBEDDING, res.getStatus());
        verify(asyncIndexingService, never()).processIndexingAsync(any(), any(), any(), any(), any());
    }

    @Test
    void importRepository_ShouldReindexWhenMissingDbContentEvenIfSameCommitSha() {
        UUID userId = UUID.randomUUID();
        UUID repoId = UUID.randomUUID();
        GitHubRepository repo = GitHubRepository.builder().id(repoId).owner("octocat").name("Hello-World").fullName("octocat/Hello-World").latestCommitSha("sha1").url("https://github.com/octocat/Hello-World").sizeKb(5L).ownerId(userId).build();
        IndexingJob completedJob = IndexingJob.builder().id(UUID.randomUUID()).repositoryId(repoId).status(IndexingStatus.COMPLETED).build();
        IndexingJob newJob = IndexingJob.builder().id(UUID.randomUUID()).repositoryId(repoId).status(IndexingStatus.PENDING).build();

        when(gitHubApiClient.parseUrl(anyString())).thenReturn(new GitHubApiClient.ParsedRepoUrl("octocat", "Hello-World", "octocat/Hello-World"));
        when(gitHubApiClient.getRepoMetadata("octocat", "Hello-World")).thenReturn(new GitHubApiClient.GitHubRepoMetadata("octocat", "Hello-World", "octocat/Hello-World", "main", 5L, false, "https://github.com/octocat/Hello-World"));
        when(gitHubApiClient.getLatestCommitSha("octocat", "Hello-World", "main")).thenReturn("sha1");
        when(repositoryRepository.findByOwnerIdAndFullName(userId, "octocat/Hello-World")).thenReturn(Optional.of(repo));
        when(indexingJobRepository.findTopByRepositoryIdOrderByStartedAtDesc(repoId)).thenReturn(Optional.of(completedJob));
        when(repositoryFileRepository.existsByRepositoryIdAndSkippedFalseAndContentIsNull(repoId)).thenReturn(true);
        when(repositoryRepository.save(any())).thenReturn(repo);
        when(indexingJobRepository.save(any())).thenReturn(newJob);

        RepositorySummaryDto res = repositoryService.importRepository(userId, new ImportRepositoryRequest("https://github.com/octocat/Hello-World"));

        assertFalse(Boolean.TRUE.equals(res.getAlreadyIndexed()));
        verify(asyncIndexingService).processIndexingAsync(repoId, newJob.getId(), "octocat", "Hello-World", "sha1");
    }

    @Test
    void reindexRepository_ShouldThrowConflict_WhenJobAlreadyRunning() {
        UUID userId = UUID.randomUUID();
        UUID repoId = UUID.randomUUID();
        GitHubRepository repo = GitHubRepository.builder().id(repoId).owner("octocat").name("Hello-World").fullName("octocat/Hello-World").ownerId(userId).build();
        IndexingJob activeJob = IndexingJob.builder().id(UUID.randomUUID()).repositoryId(repoId).status(IndexingStatus.SCANNING).build();

        when(repositoryRepository.findByIdAndOwnerId(repoId, userId)).thenReturn(Optional.of(repo));
        when(indexingJobRepository.findTopByRepositoryIdOrderByStartedAtDesc(repoId)).thenReturn(Optional.of(activeJob));

        assertThrows(ConflictException.class, () -> repositoryService.reindexRepository(userId, repoId));
        verify(asyncIndexingService, never()).processIndexingAsync(any(), any(), any(), any(), any());
    }

    @Test
    void reindexRepository_ShouldSurfaceDeletedRepoError_AndAllowReindexAfterFailedJob() {
        UUID userId = UUID.randomUUID();
        UUID repoId = UUID.randomUUID();
        GitHubRepository repo = GitHubRepository.builder().id(repoId).owner("octocat").name("Deleted").fullName("octocat/Deleted").defaultBranch("main").ownerId(userId).build();
        IndexingJob failedJob = IndexingJob.builder().id(UUID.randomUUID()).repositoryId(repoId).status(IndexingStatus.FAILED).build();

        when(repositoryRepository.findByIdAndOwnerId(repoId, userId)).thenReturn(Optional.of(repo));
        when(indexingJobRepository.findTopByRepositoryIdOrderByStartedAtDesc(repoId)).thenReturn(Optional.of(failedJob));
        when(gitHubApiClient.getRepoMetadata("octocat", "Deleted")).thenThrow(new GitHubApiException("Repository not found or is private", 404));

        assertThrows(GitHubApiException.class, () -> repositoryService.reindexRepository(userId, repoId));
    }

    @Test
    void crossUserIsolation_ShouldBlockAccessToAnotherUsersRepoAndConversation() {
        UUID userB = UUID.randomUUID();
        UUID repoA = UUID.randomUUID();
        UUID convA = UUID.randomUUID();

        when(repositoryRepository.findByIdAndOwnerId(repoA, userB)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> repositoryService.getRepositoryDetail(userB, repoA));
        assertThrows(ResourceNotFoundException.class, () -> repositoryService.getFileContent(userB, repoA, "src/App.java"));

        ConversationRepository convRepo = Mockito.mock(ConversationRepository.class);
        MessageRepository msgRepo = Mockito.mock(MessageRepository.class);
        ChatService chatService = new ChatService(convRepo, msgRepo, repositoryRepository, hybridSearchService, new ContextBuilder(), Mockito.mock(AnswerGenerationService.class));

        when(convRepo.findByIdAndUserId(convA, userB)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> chatService.getConversationMessages(userB, convA));
    }
}
