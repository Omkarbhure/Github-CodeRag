package com.example.coderag.controller;

import com.example.coderag.dto.SearchAnswerResponseDto;
import com.example.coderag.dto.SearchRequestDto;
import com.example.coderag.ratelimit.RateLimiterService;
import com.example.coderag.security.UserPrincipal;
import com.example.coderag.service.SearchAnswerService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/repositories")
public class SearchAnswerController {

    private final SearchAnswerService searchAnswerService;
    private final RateLimiterService rateLimiterService;

    public SearchAnswerController(SearchAnswerService searchAnswerService, RateLimiterService rateLimiterService) {
        this.searchAnswerService = searchAnswerService;
        this.rateLimiterService = rateLimiterService;
    }

    @PostMapping("/{id}/search-answer")
    public ResponseEntity<SearchAnswerResponseDto> searchWithAnswer(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable UUID id,
            @Valid @RequestBody SearchRequestDto request
    ) {
        rateLimiterService.checkRateLimit(principal.getId(), RateLimiterService.ActionType.CHAT);
        SearchAnswerResponseDto response = searchAnswerService.searchAndAnswer(principal.getId(), id, request);
        return ResponseEntity.ok(response);
    }
}
