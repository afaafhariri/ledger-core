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
import io.jsonwebtoken.JwtException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
@Slf4j
public class AuthService {

    private static final String REFRESH_KEY_PREFIX = "auth:refresh:";
    private static final String REVOKED_KEY_PREFIX = "auth:revoked:";

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final StringRedisTemplate redisTemplate;

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        String normalizedEmail = request.getEmail().trim().toLowerCase();
        if (userRepository.existsByEmail(normalizedEmail)) {
            throw new ConflictException("User already registered with email: " + normalizedEmail);
        }

        User user = new User();
        user.setFullName(request.getFullName().trim());
        user.setEmail(normalizedEmail);
        user.setPhone(request.getPhone().trim());
        user.setPasswordHash(passwordEncoder.encode(request.getPassword()));
        user.setRole(Role.ROLE_USER);
        user.setStatus(UserStatus.ACTIVE);

        User saved = userRepository.save(user);
        log.info("User registered: {} ({})", saved.getEmail(), saved.getId());
        return issueTokenPair(saved);
    }

    public AuthResponse login(LoginRequest request) {
        String normalizedEmail = request.getEmail().trim().toLowerCase();
        User user = userRepository.findByEmail(normalizedEmail)
                .orElseThrow(() -> new UnauthorizedException("Invalid email or password"));

        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new UnauthorizedException("User account is locked");
        }

        if (!passwordEncoder.matches(request.getPassword(), user.getPasswordHash())) {
            throw new UnauthorizedException("Invalid email or password");
        }

        log.info("User logged in: {}", user.getEmail());
        return issueTokenPair(user);
    }

    public AuthResponse refresh(RefreshTokenRequest request) {
        Claims claims;
        try {
            claims = jwtService.parseAndValidate(request.getRefreshToken());
        } catch (JwtException e) {
            throw new UnauthorizedException("Invalid or expired refresh token");
        }

        if (!"REFRESH".equals(claims.get("type", String.class))) {
            throw new UnauthorizedException("Invalid token type");
        }

        String jti = claims.getId();
        String redisKey = REFRESH_KEY_PREFIX + jti;
        String storedUserId = redisTemplate.opsForValue().get(redisKey);
        if (storedUserId == null || !storedUserId.equals(claims.getSubject())) {
            throw new UnauthorizedException("Refresh token has been revoked or expired");
        }

        User user = userRepository.findById(storedUserId)
                .orElseThrow(() -> new UnauthorizedException("User not found"));

        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new UnauthorizedException("User account is locked");
        }

        // Rotate refresh token: revoke old jti before issuing new pair
        redisTemplate.delete(redisKey);
        log.info("Refresh token rotated for user: {}", user.getId());
        return issueTokenPair(user);
    }

    public void logout(String authHeader, String refreshToken) {
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            String accessToken = authHeader.substring(7);
            try {
                Claims claims = jwtService.parseAndValidate(accessToken);
                String jti = claims.getId();
                Date exp = claims.getExpiration();
                if (jti != null && exp != null) {
                    long remainingMs = exp.getTime() - System.currentTimeMillis();
                    if (remainingMs > 0) {
                        redisTemplate.opsForValue().set(
                                REVOKED_KEY_PREFIX + jti,
                                "1",
                                remainingMs,
                                TimeUnit.MILLISECONDS
                        );
                    }
                }
            } catch (JwtException ignored) {
                // Token already invalid/expired
            }
        }

        if (refreshToken != null && !refreshToken.isBlank()) {
            try {
                Claims claims = jwtService.parseAndValidate(refreshToken);
                if (claims.getId() != null) {
                    redisTemplate.delete(REFRESH_KEY_PREFIX + claims.getId());
                }
            } catch (JwtException ignored) {
                // Token already invalid/expired
            }
        }
    }

    private AuthResponse issueTokenPair(User user) {
        String accessToken = jwtService.generateAccessToken(user);
        String refreshToken = jwtService.generateRefreshToken(user);

        Claims refreshClaims = jwtService.parseAndValidate(refreshToken);
        redisTemplate.opsForValue().set(
                REFRESH_KEY_PREFIX + refreshClaims.getId(),
                user.getId(),
                jwtService.getRefreshTokenExpirationMs(),
                TimeUnit.MILLISECONDS
        );

        return AuthResponse.builder()
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .tokenType("Bearer")
                .expiresInSeconds(jwtService.getAccessTokenExpirationSeconds())
                .userId(user.getId())
                .email(user.getEmail())
                .role(user.getRole().name())
                .build();
    }
}
