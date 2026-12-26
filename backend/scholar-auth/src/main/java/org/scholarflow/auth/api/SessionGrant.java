package org.scholarflow.auth.api;

import java.time.Instant;
import java.util.Objects;

/** 只在响应组装前短暂携带原始不透明令牌，数据库永不保存它。 */
public record SessionGrant(String token, Account account, Instant expiresAt) {
    @Override
    public String toString() {
        return "SessionGrant[redacted]";
    }

    public SessionGrant {
        Objects.requireNonNull(token, "token");
        Objects.requireNonNull(account, "account");
        Objects.requireNonNull(expiresAt, "expiresAt");
    }
}
