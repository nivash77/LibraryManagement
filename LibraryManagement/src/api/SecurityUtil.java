package api;

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * Minimal security helpers (no external deps): PBKDF2 password hashing and
 * HMAC-SHA256 signed tokens. Tokens are stateless signed payloads (exp + uid + role).
 */
public final class SecurityUtil {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int ITERATIONS = 120_000;
    private static final int KEY_LEN = 256;
    private static final String SECRET = System.getenv().getOrDefault("APP_SECRET", "library-dev-secret-change-me");
    private static final long TTL_MS = 1000L * 60 * 60 * 12; // 12h

    private SecurityUtil() {}

    public static String hashPassword(String password) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        byte[] hash = pbkdf2(password.toCharArray(), salt, ITERATIONS);
        return "pbkdf2$" + ITERATIONS + "$" + b64(salt) + "$" + b64(hash);
    }

    public static boolean verifyPassword(String password, String stored) {
        if (stored == null || password == null) return false;
        if (stored.startsWith("pbkdf2$")) {
            try {
                String[] parts = stored.split("\\$");
                if (parts.length != 4) return false;
                int it = Integer.parseInt(parts[1]);
                byte[] salt = b64decode(parts[2]);
                byte[] expected = b64decode(parts[3]);
                byte[] actual = pbkdf2(password.toCharArray(), salt, it);
                return MessageDigest.isEqual(expected, actual);
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
        // Legacy plain-text password (migration path): constant-time compare.
        return MessageDigest.isEqual(stored.getBytes(StandardCharsets.UTF_8), password.getBytes(StandardCharsets.UTF_8));
    }

    public static boolean isLegacyPassword(String stored) {
        return stored != null && !stored.startsWith("pbkdf2$");
    }

    public static String issueToken(int userId, String role) {
        long exp = System.currentTimeMillis() + TTL_MS;
        String payload = "uid=" + userId + "&role=" + role + "&exp=" + exp;
        String payloadB64 = b64(payload.getBytes(StandardCharsets.UTF_8));
        return payloadB64 + "." + sign(payloadB64);
    }

    public static Map<String, String> verifyToken(String token) {
        if (token == null || token.isBlank()) return null;
        String[] parts = token.split("\\.", 2);
        if (parts.length != 2) return null;
        if (!MessageDigest.isEqual(sign(parts[0]).getBytes(StandardCharsets.UTF_8), parts[1].getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        String payload = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
        Map<String, String> map = new HashMap<>();
        for (String pair : payload.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) map.put(pair.substring(0, eq), pair.substring(eq + 1));
        }
        long exp = Long.parseLong(map.getOrDefault("exp", "0"));
        if (System.currentTimeMillis() > exp) return null;
        return map;
    }

    private static String sign(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return b64(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] pbkdf2(char[] password, byte[] salt, int iterations) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, KEY_LEN);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return skf.generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] b64decode(String s) {
        try {
            return Base64.getUrlDecoder().decode(s);
        } catch (IllegalArgumentException e) {
            return Base64.getDecoder().decode(s);
        }
    }
}
