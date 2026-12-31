package com.example.coderag.dto;

import java.util.List;

public class SearchAnswerResponseDto {

    private String query;
    private String answer;
    private String answerError;
    private List<SearchResultDto> sources;

    public SearchAnswerResponseDto() {
    }

    public SearchAnswerResponseDto(String query, String answer, String answerError, List<SearchResultDto> sources) {
        this.query = query;
        this.answer = answer;
        this.answerError = answerError;
        this.sources = sources;
    }

    public String getQuery() {
        return query;
    }

    public void setQuery(String query) {
        this.query = query;
    }

    public String getAnswer() {
        return answer;
    }

    public void setAnswer(String answer) {
        this.answer = answer;
    }

    public String getAnswerError() {
        return answerError;
    }

    public void setAnswerError(String answerError) {
        this.answerError = answerError;
    }

    public List<SearchResultDto> getSources() {
        return sources;
    }

    public void setSources(List<SearchResultDto> sources) {
        this.sources = sources;
    }
}
