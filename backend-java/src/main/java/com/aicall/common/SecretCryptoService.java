package com.aicall.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;

@Service
public class SecretCryptoService {
    private static final Logger log = LoggerFactory.getLogger(SecretCryptoService.class);
    public static final String MASK = "********";
    private static final String PREFIX = "enc:v1:";
    private static final int GCM_IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;

    private static final Set<String> SECRET_EXACT_OR_SUFFIX = Set.of(
            "password", "apikey", "apisecret", "authtoken", "nlstoken", "webhooktoken",
            "accesskeyid", "accesskeysecret", "secretkey", "secretid", "clientsecret", "secret"
    );

    private final SecretKeySpec keySpec;
    private final SecureRandom random = new SecureRandom();

    public SecretCryptoService(@Value("${aicall.security.master-key}") String masterKey) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] keyBytes = sha.digest(masterKey.getBytes(StandardCharsets.UTF_8));
            this.keySpec = new SecretKeySpec(keyBytes, "AES");
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize AES-GCM master key", e);
        }
    }

    public boolean isSecretField(String fieldName) {
        if (fieldName == null) return false;
        String norm = fieldName.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
        if (norm.contains("maxtoken") || norm.contains("prompttoken") || norm.contains("totaltoken")) {
            return false;
        }
        if (norm.equals("token")) return true;
        return SECRET_EXACT_OR_SUFFIX.stream().anyMatch(norm::endsWith);
    }

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) return "";
        if (plaintext.startsWith(PREFIX)) return plaintext;
        try {
            byte[] iv = new byte[GCM_IV_LEN];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (Exception e) {
            throw new IllegalStateException("Encrypt failed", e);
        }
    }

    public String decrypt(String ciphertext) {
        if (ciphertext == null || ciphertext.isEmpty()) return "";
        if (!ciphertext.startsWith(PREFIX)) return ciphertext;
        try {
            byte[] combined = Base64.getDecoder().decode(ciphertext.substring(PREFIX.length()));
            byte[] iv = Arrays.copyOfRange(combined, 0, GCM_IV_LEN);
            byte[] data = Arrays.copyOfRange(combined, GCM_IV_LEN, combined.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_BITS, iv));
            return new String(cipher.doFinal(data), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("Failed to decrypt field, returning empty string: {}", e.getMessage());
            return "";
        }
    }

    /**
     * Merge incoming config map with existing stored map:
     * - Secret fields with MASK ("********") keep existing encrypted value
     * - New non-empty secret fields get encrypted
     */
    public Map<String, Object> mergeAndEncrypt(Map<String, Object> existing, Map<String, Object> incoming) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (existing != null) merged.putAll(existing);
        if (incoming == null) return merged;

        for (Map.Entry<String, Object> entry : incoming.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            if (isSecretField(key)) {
                String str = val == null ? "" : String.valueOf(val);
                if (MASK.equals(str)) {
                    // keep existing encrypted value
                    continue;
                }
                merged.put(key, str.isEmpty() ? "" : encrypt(str));
            } else {
                merged.put(key, val);
            }
        }
        return merged;
    }

    /**
     * Return masked view for Admin UI: never leaks plaintext secrets.
     */
    public Map<String, Object> maskForDisplay(Map<String, Object> stored, List<String> configuredOut) {
        Map<String, Object> view = new LinkedHashMap<>();
        if (stored == null) return view;
        for (Map.Entry<String, Object> entry : stored.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            if (isSecretField(key)) {
                String raw = val == null ? "" : String.valueOf(val);
                if (!raw.isEmpty()) {
                    view.put(key, MASK);
                    if (configuredOut != null) configuredOut.add(key);
                } else {
                    view.put(key, "");
                }
            } else {
                view.put(key, val);
            }
        }
        return view;
    }

    /**
     * Decrypt map strictly for internal voice-runtime sync over authenticated localhost/intranet.
     */
    public Map<String, Object> decryptForRuntime(Map<String, Object> stored) {
        Map<String, Object> plain = new LinkedHashMap<>();
        if (stored == null) return plain;
        for (Map.Entry<String, Object> entry : stored.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            if (isSecretField(key) && val instanceof String s) {
                plain.put(key, decrypt(s));
            } else {
                plain.put(key, val);
            }
        }
        return plain;
    }
}
