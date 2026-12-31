package com.example.coderag.service;

import com.example.coderag.chat.AnswerGenerationService;
import com.example.coderag.chat.ContextBuilder;
import com.example.coderag.dto.SearchAnswerResponseDto;
import com.example.coderag.dto.SearchRequestDto;
import com.example.coderag.dto.SearchResultDto;
import com.example.coderag.exception.ResourceNotFoundException;
import com.example.coderag.repository.GitHubRepositoryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

@Service
public class SearchAnswerService {

    private static final Logger log = LoggerFactory.getLogger(SearchAnswerService.class);

    private static final int MAX_CONTEXT_CHUNKS = 8;
    private static final int MAX_CONTEXT_CHARS = 8000;

    private final GitHubRepositoryRepository repositoryRepository;
    private final HybridSearchService hybridSearchService;
    private final ContextBuilder contextBuilder;
    private final AnswerGenerationService answerGenerationService;

    public SearchAnswerService(
            GitHubRepositoryRepository repositoryRepository,
            HybridSearchService hybridSearchService,
            ContextBuilder contextBuilder,
            AnswerGenerationService answerGenerationService
    ) {
        this.repositoryRepository = repositoryRepository;
        this.hybridSearchService = hybridSearchService;
        this.contextBuilder = contextBuilder;
        this.answerGenerationService = answerGenerationService;
    }

    @Transactional(readOnly = true)
    public SearchAnswerResponseDto searchAndAnswer(UUID userId, UUID repositoryId, SearchRequestDto request) {
        repositoryRepository.findByIdAndOwnerId(repositoryId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repositoryId));

        String query = request.getQuery().trim();
        int topK = request.getTopK() != null ? request.getTopK() : 10;

        List<SearchResultDto> results = hybridSearchService.search(repositoryId, query, topK);
        if (results == null || results.isEmpty()) {
            return new SearchAnswerResponseDto(
                    query,
                    "I could not find any matching code or documentation snippets in the indexed repository for this query.",
                    null,
                    Collections.emptyList()
            );
        }

        String context = contextBuilder.buildContext(results, Math.min(results.size(), MAX_CONTEXT_CHUNKS), MAX_CONTEXT_CHARS);
        String prompt = """
                Analyze the retrieved repository files and answer the developer's query clearly in natural language.
                - Start with a direct summary answer in plain English.
                - Use concise bullet points when listing technologies, modules, endpoints, or steps.
                - Cite every claim inline using EXACTLY [filePath:startLine-endLine].
                - Do not invent facts outside the provided snippets.

                Developer Query: %s
                """.formatted(query);

        try {
            String answer = answerGenerationService.generateAnswer(prompt, context, Collections.emptyList());
            return new SearchAnswerResponseDto(query, answer, null, results);
        } catch (Exception ex) {
            log.warn("Search succeeded for repo {} ({} chunks), but AI answer synthesis failed: {}",
                    repositoryId, results.size(), ex.getMessage());
            String errMsg = ex.getMessage() != null && !ex.getMessage().isBlank()
                    ? ex.getMessage()
                    : "Could not synthesize AI answer right now.";
            return new SearchAnswerResponseDto(query, null, errMsg, results);
        }
    }
}
