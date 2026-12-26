package org.scholarflow.processing.cleaning;

import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Optional;

public final class Normalization {
    private Normalization() {}

    public static boolean validYear(Integer year, Instant collectedAt) {
        if (year == null || year < 1800 || year > 9999) return false;
        // 允许比采集时的 UTC 年份早或最多晚一年，包括采集时间为 Instant.MAX 的情况。
        Instant earliest = LocalDate.of(year - 1, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant();
        return !collectedAt.isBefore(earliest);
    }

    static String display(String value) {
        if (value == null) {
            return null;
        }
        return Normalizer.normalize(value, Normalizer.Form.NFC).strip();
    }

    public static String comparison(String value) {
        if (value == null) {
            return "";
        }
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC);
        return caseFold(collapseWhitespace(normalized));
    }

    public static Optional<String> doi(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String value = raw.strip();
        String lower = value.toLowerCase(Locale.ROOT);
        for (String prefix :
                new String[] {
                    "doi:",
                    "https://doi.org/",
                    "http://doi.org/",
                    "https://dx.doi.org/",
                    "http://dx.doi.org/"
                }) {
            if (lower.startsWith(prefix)) {
                value = value.substring(prefix.length()).strip();
                break;
            }
        }
        String normalized = value.toLowerCase(Locale.ROOT);
        return normalized.matches("10\\.[0-9]{4,9}/\\S+")
                ? Optional.of(normalized)
                : Optional.empty();
    }

    public static Optional<String> orcid(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String value = raw.strip();
        String lower = value.toLowerCase(Locale.ROOT);
        for (String prefix : new String[] {"https://orcid.org/", "http://orcid.org/", "orcid:"}) {
            if (lower.startsWith(prefix)) {
                value = value.substring(prefix.length()).strip();
                break;
            }
        }
        String normalized = value.toUpperCase(Locale.ROOT);
        if (!normalized.matches("\\d{4}-\\d{4}-\\d{4}-\\d{3}[0-9X]")
                || !validOrcidChecksum(normalized)) {
            return Optional.empty();
        }
        return Optional.of(normalized);
    }

    private static boolean validOrcidChecksum(String value) {
        String digits = value.replace("-", "");
        int total = 0;
        for (int index = 0; index < 15; index++) {
            total = (total + Character.digit(digits.charAt(index), 10)) * 2;
        }
        int remainder = total % 11;
        int result = (12 - remainder) % 11;
        char expected = result == 10 ? 'X' : Character.forDigit(result, 10);
        return digits.charAt(15) == expected;
    }

    private static String collapseWhitespace(String value) {
        StringBuilder result = new StringBuilder(value.length());
        boolean pendingSpace = false;
        for (int offset = 0; offset < value.length(); ) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (Character.isWhitespace(codePoint)) {
                pendingSpace = !result.isEmpty();
            } else {
                if (pendingSpace) {
                    result.append(' ');
                    pendingSpace = false;
                }
                result.appendCodePoint(codePoint);
            }
        }
        return result.toString();
    }

    private static String caseFold(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int offset = 0; offset < value.length(); ) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);
            switch (codePoint) {
                case 0x00DF, 0x1E9E -> result.append("ss");
                case 0x0130 -> result.append("i\u0307");
                case 0x0131 -> result.appendCodePoint(0x0131);
                case 0x017F -> result.append('s');
                case 0x03C2 -> result.appendCodePoint(0x03C3);
                default -> result.appendCodePoint(Character.toLowerCase(codePoint));
            }
        }
        return result.toString();
    }
}
