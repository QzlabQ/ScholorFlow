package org.scholarflow.portal.infrastructure;

import java.net.URI;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Applies the public-search contact rules to portal text before it leaves the database boundary.
 */
final class PortalPublicText {
    private static final Pattern EMAIL =
            Pattern.compile("[\\p{L}\\p{N}._%+-]+@[\\p{L}\\p{N}.-]+[.]\\p{L}{2,}");
    private static final Pattern PHONE = Pattern.compile("[0-9](?:[\\s.()/_-]*[0-9]){6}");
    private static final Pattern YEAR_RANGE =
            Pattern.compile(
                    "(?<![0-9])(?:18|19|20|21)[0-9]{2}\\s*[-–—]\\s*(?:18|19|20|21)[0-9]{2}(?![0-9])");
    private static final Pattern PATENT_NUMBER =
            Pattern.compile(
                    "(?:[0-9]{12,14}(?:[.][0-9X])?|(?:CN|ZL)[0-9]{8,14}(?:[.][0-9X])?[A-Z]?)");
    private static final Pattern DOI_NUMBER =
            Pattern.compile("10[.][0-9]{4,9}/[-._;():+~,A-Za-z0-9]+");
    private static final Pattern PUBLIC_PATH = Pattern.compile("[A-Za-z0-9_./~():+,-]*");
    private static final Pattern PUBLIC_QUERY =
            Pattern.compile(
                    "id=(?:[A-Za-z]?[0-9]{1,10}|[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12})");
    private static final String DOI = "10[.][0-9]{4,9}/[-._;():+~,A-Za-z0-9]+";
    private static final Pattern BIBLIOGRAPHIC_URL =
            Pattern.compile(
                    "https://(?:openalex[.]org/W[0-9]{1,10}"
                            + "|api[.]openalex[.]org/works/(?:W[0-9]{1,10}|https://doi[.]org/"
                            + DOI
                            + ")(?:[?]select=id,doi,title,publication_year,publication_date)?"
                            + "|api[.]crossref[.]org/works/"
                            + DOI
                            + ")|(?i:https?://(?:dx[.])?doi[.]org/"
                            + DOI
                            + ")");

    private PortalPublicText() {}

    static JsonNode sanitize(JsonNode root) {
        ObjectNode object = (ObjectNode) root;
        clean(object, "display_text", "已隐藏");
        if (object.has("scholar")) {
            ObjectNode scholar = (ObjectNode) object.path("scholar");
            clean(scholar, "name", "已隐藏");
            clean(scholar, "research_area", "已隐藏");
            institutions(scholar.path("institutions"));
            sources(scholar);
        } else {
            clean(object, "title", "已隐藏");
            institutions(object.path("institutions"));
            institutions(object.path("domains"));
            for (JsonNode author : object.path("authors")) {
                ObjectNode byline = (ObjectNode) author;
                clean(byline, "raw_name", "署名已隐藏");
                institutions(byline.path("institutions"));
                List<JsonNode> roles = new ArrayList<>();
                byline.path("roles").forEach(roles::add);
                ArrayNode safeRoles = byline.putArray("roles");
                for (JsonNode role : roles) {
                    String value = role.asString();
                    if (!containsContact(value)) safeRoles.add(value);
                }
            }
            List<JsonNode> codes = new ArrayList<>();
            object.path("identifiers").forEach(codes::add);
            ArrayNode safeCodes = object.putArray("identifiers");
            for (JsonNode code : codes) {
                String value = code.asString();
                if (!containsContact(value)
                        || PATENT_NUMBER.matcher(value).matches()
                        || DOI_NUMBER.matcher(value).matches()) safeCodes.add(value);
            }
            sources(object);
        }
        return object;
    }

    private static void clean(ObjectNode object, String key, String fallback) {
        if (!object.hasNonNull(key)) return;
        String value = object.path(key).asString();
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC);
        if (!containsContact(normalized)) return;
        String withoutEmail = EMAIL.matcher(normalized).replaceAll("").strip();
        object.put(
                key,
                withoutEmail.isEmpty() || containsContact(withoutEmail) ? fallback : withoutEmail);
    }

    private static void institutions(JsonNode values) {
        for (JsonNode item : values) clean((ObjectNode) item, "name", "已隐藏");
    }

    private static void sources(ObjectNode object) {
        List<JsonNode> prior = new ArrayList<>();
        object.path("sources").forEach(prior::add);
        ArrayNode safe = object.putArray("sources");
        for (JsonNode source : prior) {
            if (!safeUrl(source.path("source_url").asString())) continue;
            ObjectNode item = (ObjectNode) source;
            clean(item, "source_name", "已隐藏");
            safe.add(item);
        }
    }

    private static boolean containsContact(String text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        if (normalized.contains("@") || EMAIL.matcher(normalized).find()) return true;
        return PHONE.matcher(YEAR_RANGE.matcher(normalized).replaceAll("")).find();
    }

    private static boolean safeUrl(String url) {
        try {
            if (url.length() <= 2048 && BIBLIOGRAPHIC_URL.matcher(url).matches()) return true;
            URI uri = URI.create(url);
            return url.length() <= 2048
                    && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                    && uri.getHost() != null
                    && uri.getUserInfo() == null
                    && uri.getRawFragment() == null
                    && PUBLIC_PATH.matcher(uri.getPath()).matches()
                    && !containsContact(uri.getPath())
                    && (uri.getRawQuery() == null
                            || PUBLIC_QUERY.matcher(uri.getRawQuery()).matches());
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }
}
