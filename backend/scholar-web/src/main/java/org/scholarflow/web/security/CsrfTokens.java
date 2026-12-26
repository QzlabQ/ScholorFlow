package org.scholarflow.web.security;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 为匿名访客或当前会话生成绑定的同源防伪值。 */
public final class CsrfTokens {
    public static final String GUEST_COOKIE = "__Host-sf_guest";
    public static final String SESSION_COOKIE = "__Host-sf_session";
    private static final String HMAC = "HmacSHA256";
    private final byte[] key;

    public CsrfTokens(String key) {
        if (key == null || key.isBlank()) throw new IllegalArgumentException("SF_REQUEST_HMAC_KEY");
        this.key = key.getBytes(StandardCharsets.UTF_8).clone();
    }

    public String issue(String binding) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(sign(binding));
    }

    /** 仅在访客防伪校验通过后生成回执主体，避免将 Cookie 或防伪值传给业务层。 */
    public UUID guestContextId(String guestToken) {
        if (!validGuestToken(guestToken)) throw new IllegalArgumentException("guest");
        var bytes = ByteBuffer.wrap(sign("receipt-guest:" + guestToken));
        return new UUID(bytes.getLong(), bytes.getLong());
    }

    private byte[] sign(String binding) {
        if (binding == null || binding.isBlank()) throw new IllegalArgumentException("binding");
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key, HMAC));
            return mac.doFinal(binding.getBytes(StandardCharsets.UTF_8));
        } catch (Exception impossible) {
            throw new IllegalStateException("无法生成防伪值", impossible);
        }
    }

    public boolean verify(String token, String binding) {
        if (token == null || binding == null || token.length() != 43) return false;
        try {
            byte[] expected = issue(binding).getBytes(StandardCharsets.US_ASCII);
            return MessageDigest.isEqual(expected, token.getBytes(StandardCharsets.US_ASCII));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public static String guestBinding(String guestToken) {
        return "guest:" + guestToken;
    }

    public static String sessionBinding(String sessionToken) {
        return "session:" + sessionToken;
    }

    public static boolean validGuestToken(String value) {
        return value != null && value.length() == 43 && value.matches("[A-Za-z0-9_-]{43}");
    }

    public static String newGuestToken() {
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
