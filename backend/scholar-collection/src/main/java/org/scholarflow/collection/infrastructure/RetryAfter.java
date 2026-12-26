package org.scholarflow.collection.infrastructure;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

/** 将 HTTP Retry-After 解析为来源恢复时间。 */
public final class RetryAfter {
    // 将过远的等待期限限定到四位年份，避免 Java 与数据库时间范围不一致。
    private static final Instant MAX_STORABLE = Instant.parse("9999-12-31T23:59:59Z");

    private RetryAfter() {}

    public static Optional<Instant> parse(String value, Instant now) {
        if (value == null || value.isBlank() || value.length() > 128) return Optional.empty();
        String trimmed = value.trim();
        try {
            if (trimmed.matches("[0-9]+")) {
                return storable(now.plusSeconds(Long.parseLong(trimmed)));
            }
            Instant date =
                    ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return storable(date.isAfter(now) ? date : now);
        } catch (DateTimeException | ArithmeticException | NumberFormatException error) {
            return Optional.empty();
        }
    }

    private static Optional<Instant> storable(Instant value) {
        return value.isAfter(MAX_STORABLE) ? Optional.empty() : Optional.of(value);
    }
}
