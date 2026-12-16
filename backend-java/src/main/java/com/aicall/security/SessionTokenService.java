package com.aicall.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

@Service
public class SessionTokenService {
    public static final String COOKIE_NAME = "AICALL_SESSION";

    private final byte[] secretBytes;
    private final long ttlSeconds;

    public SessionTokenService(
            @Value("${aicall.security.session-secret}") String secret,
            @Value("${aicall.security.session-ttl-seconds:86400}") long ttlSeconds
    ) {
        this.secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        this.ttlSeconds = ttlSeconds;
    }

    public long getTtlSeconds() {
        return ttlSeconds;
    }

    public String sign(Long userId, String username, String role, int tokenVersion) {
        long exp = Instant.now().getEpochSecond() + ttlSeconds;
        String payload = userId + "|" + username + "|" + role + "|" + tokenVersion + "|" + exp;
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        String sig = hmac(encoded);
        return encoded + "." + sig;
    }

    public ParsedToken verify(String token) {
        if (token == null || token.isBlank()) return null;
        int dot = token.indexOf('.');
        if (dot <= 0 || dot >= token.length() - 1) return null;
        String encoded = token.substring(0, dot);
        String sig = token.substring(dot + 1);
        String expected = hmac(encoded);
        if (!MessageDigest.isEqual(sig.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
            String[] parts = decoded.split("\\|");
            if (parts.length != 5) return null;
            int ver = Integer.parseInt(parts[3]);
            long exp = Long.parseLong(parts[4]);
            if (Instant.now().getEpochSecond() > exp) return null;
            return new ParsedToken(Long.parseLong(parts[0]), parts[1], parts[2], ver, exp);
        } catch (Exception e) {
            return null;
        }
    }

    private String hmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secretBytes, "HmacSHA256"));
            byte[] raw = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC sign failed", e);
        }
    }

    public record ParsedToken(Long userId, String username, String role, int tokenVersion, long exp) {}
}
