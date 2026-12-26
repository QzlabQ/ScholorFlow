package org.scholarflow.collection.domain;

import java.math.BigInteger;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.scholarflow.collection.api.SourceDraft;
import org.scholarflow.collection.api.SourceException;
import org.scholarflow.collection.api.SourceException.Kind;

/** 来源名称、入口、访问频率、许可及配置版本的校验规则。 */
public final class SourceRules {
    public static final int MAX_NAME_LENGTH = 200;
    public static final int MAX_VERSION_LENGTH = 200;
    public static final int MAX_ENDPOINT_LENGTH = 2048;
    public static final int MAX_LICENSE_LENGTH = 2000;
    public static final int MIN_INTERVAL_MS = 1000;

    private static final Pattern URL_SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*://.*");
    private static final Pattern LIKELY_URL = Pattern.compile("^(?i)(?:https?|ftp|file|ws|wss):.*");
    private static final Pattern EMBEDDED_URL =
            Pattern.compile("(?i)(?:[a-zA-Z][a-zA-Z0-9+.-]*://|(?:https?|ftp|file|ws|wss):/)\\S+");
    private static final Pattern FILE_IMPORT_ENDPOINT = Pattern.compile("^文件导入[，,:：\\s]+\\S.*$");
    private static final Pattern MANUAL_VERIFICATION =
            Pattern.compile("(?i)(?:人工核验|人工查阅|manual\\s+verif)");
    private static final Pattern MANUAL_VERIFICATION_LICENSE =
            Pattern.compile("(?i)(?:人工核验|人工查阅|仅审核人|仅(?:在)?核准后由审核人查阅|manual\\s+verif)");
    private static final Pattern MANUAL_SOURCE_CODE =
            Pattern.compile("(?i)(?<![A-Za-z0-9])D0[48](?![0-9A-Za-z])");
    private static final Pattern POSITIVE_INT = Pattern.compile("[1-9][0-9]*");
    private static final Pattern SECRET_PAIR =
            Pattern.compile(
                    "(?i)(?:^|[\\s&?;,（(])(?:api[_-]?key|access[_-]?token|auth[_-]?token|client[_-]?secret|bearer|password|passwd|secret|token|signature|sig|credential)\\s*[=:]\\s*\\S+");
    private static final Set<String> SECRET_QUERY_KEYS =
            Set.of(
                    "api_key",
                    "apikey",
                    "api-key",
                    "access_token",
                    "auth_token",
                    "auth",
                    "authorization",
                    "bearer",
                    "client_secret",
                    "credential",
                    "key",
                    "passwd",
                    "password",
                    "secret",
                    "sig",
                    "signature",
                    "token");

    private SourceRules() {}

    public static SourceDraft validate(SourceDraft draft) {
        if (draft == null) throw invalid("缺少来源配置");
        String sourceName = requireText(draft.sourceName(), MAX_NAME_LENGTH, "来源名称无效");
        String endpoint = requireEndpoint(draft.endpoint(), draft.enabled());
        String licenseNote = requireText(draft.licenseNote(), MAX_LICENSE_LENGTH, "许可说明无效");
        if (draft.minIntervalMs() < MIN_INTERVAL_MS) {
            throw invalid("访问间隔不得低于 1000 毫秒");
        }
        if (draft.enabled() && draft.verifiedAt() == null) {
            throw invalid("启用来源时必须填写许可核验时间");
        }
        if (draft.enabled() && isManualVerification(sourceName, endpoint, licenseNote)) {
            throw invalid("仅供人工核验的来源必须保持停用");
        }
        return new SourceDraft(
                sourceName,
                endpoint,
                licenseNote,
                draft.enabled(),
                draft.minIntervalMs(),
                draft.verifiedAt());
    }

    /** 根据来源编号、名称、入口和许可说明判断是否属于仅限人工核验的来源。 */
    public static boolean isManualVerification(
            String sourceName, String endpoint, String licenseNote) {
        if (sourceName != null
                && (MANUAL_SOURCE_CODE.matcher(sourceName).find()
                        || MANUAL_VERIFICATION.matcher(sourceName).find())) {
            return true;
        }
        if (endpoint != null && MANUAL_VERIFICATION.matcher(endpoint).find()) {
            return true;
        }
        return licenseNote != null && MANUAL_VERIFICATION_LICENSE.matcher(licenseNote).find();
    }

    public static String requireVersion(String version) {
        return requireText(version, MAX_VERSION_LENGTH, "来源配置版本无效");
    }

    public static String nextVersion(String currentVersion) {
        String current = requireVersion(currentVersion);
        if (POSITIVE_INT.matcher(current).matches()) {
            String incremented = new BigInteger(current).add(BigInteger.ONE).toString();
            if (incremented.length() <= MAX_VERSION_LENGTH) return incremented;
        }
        return "v-" + UUID.randomUUID();
    }

    /** 读出历史数据时对可能混入的凭据再次脱敏。 */
    public static String redactEndpoint(String endpoint) {
        if (endpoint == null) return null;
        String trimmed = endpoint.strip();
        if (URL_SCHEME.matcher(trimmed).matches()) {
            return redactUrl(trimmed);
        }
        Matcher matcher = EMBEDDED_URL.matcher(trimmed);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(out, Matcher.quoteReplacement(redactUrl(matcher.group())));
        }
        matcher.appendTail(out);
        return SECRET_PAIR
                .matcher(out.toString())
                .replaceAll(match -> match.group().replaceFirst("([=:])\\s*\\S+$", "$1***"));
    }

    private static String requireEndpoint(String raw, boolean enabled) {
        String endpoint = requireText(raw, MAX_ENDPOINT_LENGTH, "来源入口无效");
        if (URL_SCHEME.matcher(endpoint).matches() || LIKELY_URL.matcher(endpoint).matches()) {
            validateUrl(endpoint);
            return endpoint;
        }
        if (SECRET_PAIR.matcher(endpoint).find()) {
            throw invalid("来源入口不得包含密钥或凭据");
        }
        Matcher matcher = EMBEDDED_URL.matcher(endpoint);
        while (matcher.find()) {
            validateUrl(matcher.group());
        }
        if (enabled) {
            if (MANUAL_VERIFICATION.matcher(endpoint).find()) {
                throw invalid("仅供人工核验的来源必须保持停用");
            }
            if (!FILE_IMPORT_ENDPOINT.matcher(endpoint).matches()) {
                throw invalid("启用来源的入口必须是有效的 HTTPS 地址或获准的文件导入说明");
            }
        }
        return endpoint;
    }

    private static void validateUrl(String value) {
        if (!URL_SCHEME.matcher(value).matches()) {
            throw invalid("来源地址格式无效");
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException error) {
            throw invalid("来源地址格式无效");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw invalid("自动采集入口仅支持 HTTPS 地址");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw invalid("来源地址缺少有效主机名");
        }
        if (uri.getRawUserInfo() != null) {
            throw invalid("来源入口不得包含用户名或密码");
        }
        if (uri.getRawFragment() != null) {
            throw invalid("来源入口不得包含片段标识");
        }
        if (containsSecretQuery(uri.getRawQuery())) {
            throw invalid("来源入口不得包含密钥或凭据参数");
        }
    }

    private static boolean containsSecretQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) return false;
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String rawKey = eq >= 0 ? pair.substring(0, eq) : pair;
            String key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            if (SECRET_QUERY_KEYS.contains(key)) return true;
        }
        return false;
    }

    private static String redactUrl(String value) {
        try {
            URI uri = URI.create(value);
            String authority = uri.getRawAuthority();
            if (uri.getRawUserInfo() != null && authority != null) {
                authority = authority.substring(authority.lastIndexOf('@') + 1);
            }
            String query = redactQuery(uri.getRawQuery());
            StringBuilder out = new StringBuilder();
            if (uri.getScheme() != null) out.append(uri.getScheme()).append("://");
            if (authority != null) out.append(authority);
            if (uri.getRawPath() != null) out.append(uri.getRawPath());
            if (query != null) out.append('?').append(query);
            return out.toString();
        } catch (IllegalArgumentException ignored) {
            return "***";
        }
    }

    private static String redactQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) return rawQuery;
        String[] parts = rawQuery.split("&", -1);
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            int eq = part.indexOf('=');
            String rawKey = eq >= 0 ? part.substring(0, eq) : part;
            String key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            if (SECRET_QUERY_KEYS.contains(key)) {
                parts[i] = eq >= 0 ? rawKey + "=***" : rawKey;
            }
        }
        return String.join("&", parts);
    }

    private static String requireText(String raw, int maxCodePoints, String message) {
        if (raw == null) throw invalid(message);
        String value = raw.strip();
        if (value.isEmpty() || value.codePointCount(0, value.length()) > maxCodePoints) {
            throw invalid(message);
        }
        if (value.chars().anyMatch(ch -> ch < 0x20 || ch == 0x7f)) {
            throw invalid(message);
        }
        return value;
    }

    private static SourceException invalid(String message) {
        return new SourceException(Kind.INVALID_INPUT, message);
    }
}
