package com.banking.apigateway.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;

@Component
@Slf4j
public class JwtAuthenticationGlobalFilter implements GlobalFilter, Ordered {

    private static final List<String> PUBLIC_PATH_PREFIXES = List.of(
            "/api/v1/auth/register",
            "/api/v1/auth/login",
            "/api/v1/auth/refresh",
            "/api/v1/payments/webhook",
            "/actuator/",
            "/swagger-ui",
            "/v3/api-docs"
    );

    private static final Pattern INTERNAL_ONLY_PATTERN = Pattern.compile(
            "^/api/v1/accounts/[^/]+/(deduct|credit|owner)$"
    );

    private final SecretKey signingKey;
    private final ReactiveStringRedisTemplate redisTemplate;

    public JwtAuthenticationGlobalFilter(
            @Value("${jwt.secret}") String secret,
            ReactiveStringRedisTemplate redisTemplate) {
        this.signingKey = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.redisTemplate = redisTemplate;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getURI().getPath();

        // Always strip client-supplied identity/internal headers to prevent spoofing
        ServerHttpRequest sanitizedRequest = exchange.getRequest().mutate()
                .headers(headers -> {
                    headers.remove("X-User-Id");
                    headers.remove("X-User-Email");
                    headers.remove("X-User-Role");
                    headers.remove("X-Internal-Service-Key");
                })
                .build();
        ServerWebExchange sanitizedExchange = exchange.mutate().request(sanitizedRequest).build();

        // Explicitly block internal service endpoints from external gateway callers
        if (INTERNAL_ONLY_PATTERN.matcher(path).matches()) {
            log.warn("Blocked external access to internal endpoint: {}", path);
            return writeError(sanitizedExchange, HttpStatus.FORBIDDEN,
                    "Forbidden", "Internal endpoint is not accessible via API Gateway");
        }

        if (isPublicPath(path)) {
            return chain.filter(sanitizedExchange);
        }

        String authHeader = sanitizedRequest.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return writeError(sanitizedExchange, HttpStatus.UNAUTHORIZED,
                    "Unauthorized", "Missing or malformed Authorization header");
        }

        String token = authHeader.substring(7);
        Claims claims;
        try {
            claims = Jwts.parser()
                    .verifyWith(signingKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
        } catch (JwtException e) {
            log.debug("JWT validation failed for path {}: {}", path, e.getMessage());
            return writeError(sanitizedExchange, HttpStatus.UNAUTHORIZED,
                    "Unauthorized", "Invalid or expired JWT token");
        }

        if (!"ACCESS".equals(claims.get("type", String.class))) {
            return writeError(sanitizedExchange, HttpStatus.UNAUTHORIZED,
                    "Unauthorized", "Invalid token type; access token required");
        }

        String jti = claims.getId();
        Mono<Boolean> revokedCheck = (jti != null && !jti.isBlank())
                ? redisTemplate.hasKey("auth:revoked:" + jti).onErrorReturn(false)
                : Mono.just(false);

        return revokedCheck.flatMap(isRevoked -> {
            if (Boolean.TRUE.equals(isRevoked)) {
                return writeError(sanitizedExchange, HttpStatus.UNAUTHORIZED,
                        "Unauthorized", "Token has been revoked");
            }

            String userId = claims.getSubject();
            String email = claims.get("email", String.class);
            String role = claims.get("role", String.class);

            ServerHttpRequest authenticatedRequest = sanitizedRequest.mutate()
                    .header("X-User-Id", userId != null ? userId : "")
                    .header("X-User-Email", email != null ? email : "")
                    .header("X-User-Role", role != null ? role : "ROLE_USER")
                    .build();

            return chain.filter(sanitizedExchange.mutate().request(authenticatedRequest).build());
        });
    }

    private boolean isPublicPath(String path) {
        return PUBLIC_PATH_PREFIXES.stream().anyMatch(path::startsWith);
    }

    private Mono<Void> writeError(ServerWebExchange exchange, HttpStatus status, String title, String detail) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String body = String.format(
                "{\"title\":\"%s\",\"status\":%d,\"detail\":\"%s\"}",
                title, status.value(), detail
        );
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        return -100;
    }
}
