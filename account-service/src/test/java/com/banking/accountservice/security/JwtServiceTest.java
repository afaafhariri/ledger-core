package com.banking.accountservice.security;

import com.banking.accountservice.model.Role;
import com.banking.accountservice.model.User;
import com.banking.accountservice.model.UserStatus;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private JwtService jwtService;
    private User user;

    @BeforeEach
    void setUp() {
        jwtService = new JwtService(
                "test-jwt-secret-key-that-is-at-least-32-characters-long!",
                900000L,
                604800000L
        );
        user = new User();
        user.setId("user-123");
        user.setEmail("alice@example.com");
        user.setRole(Role.ROLE_USER);
        user.setStatus(UserStatus.ACTIVE);
    }

    @Test
    void generateAndValidateAccessToken() {
        String token = jwtService.generateAccessToken(user);
        Claims claims = jwtService.parseAndValidate(token);

        assertThat(claims.getSubject()).isEqualTo("user-123");
        assertThat(claims.get("email", String.class)).isEqualTo("alice@example.com");
        assertThat(claims.get("role", String.class)).isEqualTo("ROLE_USER");
        assertThat(claims.get("type", String.class)).isEqualTo("ACCESS");
        assertThat(claims.getId()).isNotBlank();
    }

    @Test
    void tamperedTokenThrowsJwtException() {
        String token = jwtService.generateAccessToken(user);
        String tampered = token.substring(0, token.length() - 4) + "abcd";

        assertThatThrownBy(() -> jwtService.parseAndValidate(tampered))
                .isInstanceOf(JwtException.class);
    }

    @Test
    void expiredTokenThrowsJwtException() {
        JwtService expiredJwtService = new JwtService(
                "test-jwt-secret-key-that-is-at-least-32-characters-long!",
                -1000L,
                604800000L
        );
        String expired = expiredJwtService.generateAccessToken(user);

        assertThatThrownBy(() -> jwtService.parseAndValidate(expired))
                .isInstanceOf(JwtException.class);
    }
}
