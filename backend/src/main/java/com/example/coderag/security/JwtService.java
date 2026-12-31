package com.example.coderag.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.UUID;

@Service
public class JwtService {

    private static final Logger log = LoggerFactory.getLogger(JwtService.class);

    static final String DEV_DEFAULT_JWT_SECRET =
            "404E635266556A586E3272357538782F413F4428472B4B6250645367566B5970";

    @Value("${app.jwt.secret:}")
    private String jwtSecret;

    @Value("${app.jwt.expiration-seconds:604800}")
    private long jwtExpirationSeconds;

    @Value("${app.cookie.secure:false}")
    private boolean cookieSecure;

    @Autowired(required = false)
    private Environment environment;

    private SecretKey key;

    @PostConstruct
    public void init() {
        boolean isProduction = cookieSecure || (environment != null &&
                Arrays.stream(environment.getActiveProfiles()).anyMatch(p -> p.equalsIgnoreCase("prod") || p.equalsIgnoreCase("production")));

        if (isProduction && (jwtSecret == null || jwtSecret.isBlank() || DEV_DEFAULT_JWT_SECRET.equals(jwtSecret.trim()))) {
            throw new IllegalStateException(
                    "JWT_SECRET must be explicitly set to a strong non-default secret in production."
            );
        }

        if (jwtSecret == null || jwtSecret.isBlank()) {
            throw new IllegalStateException("JWT_SECRET must not be blank.");
        }

        byte[] keyBytes;
        if (jwtSecret.matches("^[0-9a-fA-F]+$") && jwtSecret.length() >= 64) {
            keyBytes = Decoders.BASE64URL.decode(jwtSecret);
        } else {
            keyBytes = jwtSecret.getBytes(StandardCharsets.UTF_8);
        }

        if (keyBytes.length < 32) {
            byte[] padded = new byte[32];
            System.arraycopy(keyBytes, 0, padded, 0, Math.min(keyBytes.length, 32));
            keyBytes = padded;
        }
        this.key = Keys.hmacShaKeyFor(keyBytes);
    }

    public String generateToken(UUID userId, String email, String githubUsername) {
        Instant now = Instant.now();
        Instant expiryInstant = now.plusSeconds(jwtExpirationSeconds);

        var builder = Jwts.builder()
                .subject(userId.toString())
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiryInstant))
                .signWith(key);

        if (email != null) {
            builder.claim("email", email);
        }
        if (githubUsername != null) {
            builder.claim("githubUsername", githubUsername);
        }

        return builder.compact();
    }

    public String generateToken(UserPrincipal userPrincipal) {
        return generateToken(userPrincipal.getId(), userPrincipal.getEmail(), userPrincipal.getGithubUsername());
    }

    public UUID extractUserId(String token) {
        Claims claims = extractAllClaims(token);
        return UUID.fromString(claims.getSubject());
    }

    public String extractEmail(String token) {
        Claims claims = extractAllClaims(token);
        return claims.get("email", String.class);
    }

    public boolean validateToken(String token) {
        try {
            Jwts.parser()
                    .verifyWith(key)
                    .build()
                    .parseSignedClaims(token);
            return true;
        } catch (ExpiredJwtException e) {
            log.warn("JWT token has expired: {}", e.getMessage());
        } catch (JwtException | IllegalArgumentException e) {
            log.warn("Invalid JWT token: {}", e.getMessage());
        }
        return false;
    }

    public Claims extractAllClaims(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    public long getJwtExpirationSeconds() {
        return jwtExpirationSeconds;
    }
}
