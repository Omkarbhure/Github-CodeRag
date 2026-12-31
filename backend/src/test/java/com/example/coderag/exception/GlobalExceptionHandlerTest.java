package com.example.coderag.exception;

import com.example.coderag.dto.ApiErrorResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class GlobalExceptionHandlerTest {

    @Test
    void handleGenericException_ShouldReturnGenericMessage_WithoutLeakingInternalDetails() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        Exception sensitive = new RuntimeException("SQLSTATE 42P01: relation secret_table at /app/internal/key.pem");

        ResponseEntity<ApiErrorResponse> response = handler.handleGenericException(sensitive);

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("An unexpected error occurred", response.getBody().getMessage());
        assertFalse(response.getBody().getMessage().contains("secret_table"));
        assertFalse(response.getBody().getMessage().contains("key.pem"));
    }
}
