package io.dataanaagent.app;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * AES-256-GCM credential cipher and safe masking utility.
 * Ensures API keys and database passwords are encrypted at rest and never exposed in logs or API responses.
 */
@Component
class SecretCipher {
    private static final String PREFIX = "enc:v1:";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecretKeySpec keySpec;
    private final SecureRandom random = new SecureRandom();

    SecretCipher(AgentSettings settings) {
        String envKey = System.getenv("DATA_AGENT_SECRET_KEY");
        String seed = (envKey != null && !envKey.isBlank())
                ? envKey.trim()
                : "data-ana-agent-local-aes-key::" + settings.directory().toString();
        try {
            byte[] keyBytes = MessageDigest.getInstance("SHA-256")
                    .digest(seed.getBytes(StandardCharsets.UTF_8));
            this.keySpec = new SecretKeySpec(keyBytes, "AES");
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to initialize SecretCipher", ex);
        }
    }

    String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) return "";
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            ByteBuffer buf = ByteBuffer.allocate(iv.length + encrypted.length);
            buf.put(iv);
            buf.put(encrypted);
            return PREFIX + Base64.getEncoder().encodeToString(buf.array());
        } catch (Exception ex) {
            throw new IllegalStateException("Credential encryption failed", ex);
        }
    }

    String decrypt(String ciphertext) {
        if (ciphertext == null || ciphertext.isEmpty()) return "";
        if (!ciphertext.startsWith(PREFIX)) {
            throw new IllegalStateException("Unsupported secret format");
        }
        try {
            byte[] raw = Base64.getDecoder().decode(ciphertext.substring(PREFIX.length()));
            if (raw.length <= IV_BYTES) throw new IllegalStateException("Corrupted secret payload");
            byte[] iv = new byte[IV_BYTES];
            System.arraycopy(raw, 0, iv, 0, IV_BYTES);
            byte[] body = new byte[raw.length - IV_BYTES];
            System.arraycopy(raw, IV_BYTES, body, 0, body.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, keySpec, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(body), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalStateException("Credential decryption failed", ex);
        }
    }

    static String mask(String secret) {
        if (secret == null || secret.isBlank()) return "";
        String s = secret.trim();
        if (s.length() <= 6) return "******";
        if (s.length() <= 10) return s.substring(0, 2) + "****" + s.substring(s.length() - 2);
        return s.substring(0, 4) + "****" + s.substring(s.length() - 4);
    }

    static String redactText(String text) {
        if (text == null || text.isEmpty()) return text;
        return text
                .replaceAll("(?i)(Bearer\\s+)[A-Za-z0-9._\\-]{8,}", "$1****")
                .replaceAll("(?i)(sk-[A-Za-z0-9_\\-]{6,})", "sk-****")
                .replaceAll("(?i)(password\\s*[=:]\\s*)[^\\s,;\"']+", "$1****");
    }
}
