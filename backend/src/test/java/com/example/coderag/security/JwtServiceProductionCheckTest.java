package com.example.coderag.security;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JwtServiceProductionCheckTest {

    @Test
    void init_ShouldFailInProduction_WhenUsingDevDefaultSecret() {
        JwtService jwtService = new JwtService();
        ReflectionTestUtils.setField(jwtService, "jwtSecret", JwtService.DEV_DEFAULT_JWT_SECRET);
        ReflectionTestUtils.setField(jwtService, "cookieSecure", true);

        assertThrows(IllegalStateException.class, jwtService::init);
    }

    @Test
    void init_ShouldFailInProduction_WhenSecretIsBlank() {
        JwtService jwtService = new JwtService();
        ReflectionTestUtils.setField(jwtService, "jwtSecret", "   ");
        ReflectionTestUtils.setField(jwtService, "cookieSecure", true);

        assertThrows(IllegalStateException.class, jwtService::init);
    }

    @Test
    void init_ShouldSucceedInProduction_WithCustomSecret() {
        JwtService jwtService = new JwtService();
        ReflectionTestUtils.setField(jwtService, "jwtSecret", "a9f8e7d6c5b4a39281706f5e4d3c2b1a09f8e7d6c5b4a39281706f5e4d3c2b1a");
        ReflectionTestUtils.setField(jwtService, "cookieSecure", true);

        assertDoesNotThrow(jwtService::init);
    }
}
