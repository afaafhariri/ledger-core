package com.banking.paymentservice.service;

import com.banking.paymentservice.exception.GlobalExceptionHandler.UnauthorizedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

@Component
public class RazorpaySignatureVerifier {

    private static final String HMAC_SHA256 = "HmacSHA256";

    private final String webhookSecret;

    public RazorpaySignatureVerifier(@Value("${razorpay.webhook-secret}") String webhookSecret) {
        this.webhookSecret = webhookSecret;
    }

    public void verifyOrThrow(String rawPayload, String signatureHeader) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new UnauthorizedException("Missing X-Razorpay-Signature header");
        }
        if (rawPayload == null || rawPayload.isBlank()) {
            throw new UnauthorizedException("Empty webhook payload");
        }
        String expected = computeHmacSha256Hex(rawPayload, webhookSecret);
        boolean valid = MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                signatureHeader.trim().toLowerCase().getBytes(StandardCharsets.UTF_8)
        );
        if (!valid) {
            throw new UnauthorizedException("Invalid Razorpay webhook signature");
        }
    }

    public static String computeHmacSha256Hex(String payload, String secret) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            SecretKeySpec keySpec = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256);
            mac.init(keySpec);
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 signature", e);
        }
    }
}
