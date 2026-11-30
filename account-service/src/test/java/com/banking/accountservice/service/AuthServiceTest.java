package com.banking.accountservice.service;

import com.banking.accountservice.dto.AuthResponse;
import com.banking.accountservice.dto.LoginRequest;
import com.banking.accountservice.dto.RefreshTokenRequest;
import com.banking.accountservice.dto.RegisterRequest;
import com.banking.accountservice.exception.ConflictException;
import com.banking.accountservice.exception.UnauthorizedException;
import com.banking.accountservice.model.Role;
import com.banking.accountservice.model.User;
import com.banking.accountservice.model.UserStatus;
import com.banking.accountservice.repository.UserRepository;
import com.banking.accountservice.security.JwtService;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @Mock
    private UserRepository userRepository;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;

    private PasswordEncoder passwordEncoder;
    private JwtService jwtService;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        passwordEncoder = new BCryptPasswordEncoder();
        jwtService = new JwtService(
                "test-jwt-secret-key-that-is-at-least-32-characters-long!",
                900000L,
                604800000L
        );
        authService = new AuthService(userRepository, passwordEncoder, jwtService, redisTemplate);
    }

    @Test
    void registerHashesPasswordAndIssuesTokens() {
        when(userRepository.existsByEmail("alice@example.com")).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            User u = inv.getArgument(0);
            u.setId("user-1");
            return u;
        });

        AuthResponse response = authService.register(new RegisterRequest(
                "Alice", "Alice@Example.com", "9999999999", "StrongPass123"
        ));

        assertThat(response.getUserId()).isEqualTo("user-1");
        assertThat(response.getEmail()).isEqualTo("alice@example.com");
        assertThat(response.getAccessToken()).isNotBlank();
        assertThat(response.getRefreshToken()).isNotBlank();
        verify(valueOperations).set(startsWith("auth:refresh:"), eq("user-1"), anyLong(), eq(TimeUnit.MILLISECONDS));
    }

    @Test
    void registerDuplicateEmailThrowsConflict() {
        when(userRepository.existsByEmail("alice@example.com")).thenReturn(true);

        assertThatThrownBy(() -> authService.register(new RegisterRequest(
                "Alice", "alice@example.com", "9999999999", "StrongPass123"
        ))).isInstanceOf(ConflictException.class);
    }

    @Test
    void loginRejectsWrongPassword() {
        User user = new User();
        user.setId("user-1");
        user.setEmail("alice@example.com");
        user.setPasswordHash(passwordEncoder.encode("CorrectPass123"));
        user.setRole(Role.ROLE_USER);
        user.setStatus(UserStatus.ACTIVE);

        when(userRepository.findByEmail("alice@example.com")).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> authService.login(new LoginRequest("alice@example.com", "WrongPass")))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void refreshRotatesToken() {
        User user = new User();
        user.setId("user-1");
        user.setEmail("alice@example.com");
        user.setRole(Role.ROLE_USER);
        user.setStatus(UserStatus.ACTIVE);

        String refreshToken = jwtService.generateRefreshToken(user);
        Claims claims = jwtService.parseAndValidate(refreshToken);

        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("auth:refresh:" + claims.getId())).thenReturn("user-1");
        when(userRepository.findById("user-1")).thenReturn(Optional.of(user));

        AuthResponse refreshed = authService.refresh(new RefreshTokenRequest(refreshToken));

        assertThat(refreshed.getAccessToken()).isNotBlank();
        assertThat(refreshed.getRefreshToken()).isNotEqualTo(refreshToken);
        verify(redisTemplate).delete("auth:refresh:" + claims.getId());
    }
}
