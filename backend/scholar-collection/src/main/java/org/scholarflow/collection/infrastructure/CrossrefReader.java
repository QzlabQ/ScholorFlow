package org.scholarflow.collection.infrastructure;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.scholarflow.collection.api.*;
import org.scholarflow.processing.api.RawRecord;
import tools.jackson.databind.JsonNode;

/** Crossref 单 DOI 出版登记读取器。只保留公开书目事实，不读取摘要或全文。 */
public final class CrossrefReader implements BibliographicReader {
    private static final String SOURCE = "D03 Crossref 出版登记";
    private static final String LICENSE = "Crossref 公开书目事实，仅摘录出版登记信息";

    public record Item(RawRecord record, JsonNode raw) {}

    @Override
    public URI request(BibliographicQuery query) {
        if (!query.endpoint().getHost().equalsIgnoreCase("api.crossref.org")
                || !query.endpoint().getPath().replaceAll("/+$", "").equals("/works"))
            throw new IllegalArgumentException("endpoint is not Crossref");
        if (query.cursor() == null || query.cursor().isBlank())
            throw new IllegalArgumentException("Crossref requires DOI");
        String doi =
                normalize(query.cursor())
                        .orElseThrow(() -> new IllegalArgumentException("invalid DOI"));
        return URI.create(
                query.endpoint().toString().replaceAll("/+$", "")
                        + "/"
                        + URLEncoder.encode(doi, StandardCharsets.UTF_8));
    }

    @Override
    public BibliographicPage parse(JsonNode response, URI requestUri, Instant collectedAt) {
        Item parsed = parseItem(response, requestUri, collectedAt);
        return new BibliographicPage(List.of(parsed.record()), Optional.empty());
    }

    public Item parseItem(JsonNode response, URI requestUri, Instant collectedAt) {
        JsonNode work = response.path("message");
        if (work.isMissingNode() || !work.isObject())
            throw new IllegalArgumentException("Crossref message missing");
        String doi = normalize(ReaderSupport.text(work, "DOI")).orElse("");
        if (doi.isBlank()) throw new IllegalArgumentException("Crossref DOI missing");
        String title = ReaderSupport.firstText(work, "title");
        var authors = new ArrayList<RawRecord.Author>();
        var institutions = new ArrayList<RawRecord.Institution>();
        for (var author : work.path("author")) {
            String family = ReaderSupport.text(author, "family"),
                    given = ReaderSupport.text(author, "given");
            String name = String.join(" ", List.of(given, family)).strip();
            if (name.isBlank()) continue;
            var affiliations = new ArrayList<String>();
            for (var affiliation : author.path("affiliation")) {
                String a = ReaderSupport.text(affiliation, "name");
                if (!a.isBlank()) {
                    affiliations.add(a);
                    institutions.add(new RawRecord.Institution(a, ""));
                }
            }
            authors.add(
                    new RawRecord.Author(name, ReaderSupport.text(author, "ORCID"), affiliations));
        }
        Instant published = date(work.path("published")).orElse(collectedAt);
        var ids = List.of(ReaderSupport.doi(doi), ReaderSupport.sourceIdentifier(doi));
        return new Item(
                new RawRecord(
                        ReaderSupport.id(SOURCE, doi),
                        new RawRecord.Source(
                                SOURCE, requestUri.toString(), collectedAt, LICENSE, doi),
                        "paper",
                        title,
                        year(work),
                        ids,
                        authors,
                        institutions,
                        List.of(),
                        1),
                work);
    }

    private static String year(JsonNode work) {
        var parts = work.path("published").path("date-parts");
        return parts.isArray() && !parts.isEmpty() && !parts.get(0).isEmpty()
                ? parts.get(0).get(0).asText()
                : "";
    }

    private static Optional<Instant> date(JsonNode published) {
        var parts = published.path("date-parts");
        if (!parts.isArray()
                || parts.isEmpty()
                || !parts.get(0).isArray()
                || parts.get(0).isEmpty()) return Optional.empty();
        var p = parts.get(0);
        int year = p.get(0).asInt();
        int month = p.size() > 1 ? p.get(1).asInt() : 1;
        int day = p.size() > 2 ? p.get(2).asInt() : 1;
        try {
            return Optional.of(
                    LocalDate.of(year, month, day).atStartOfDay(ZoneOffset.UTC).toInstant());
        } catch (DateTimeException e) {
            return Optional.empty();
        }
    }

    static Optional<String> normalize(String raw) {
        if (raw == null) return Optional.empty();
        String v = raw.strip().toLowerCase(Locale.ROOT);
        for (String prefix :
                List.of(
                        "doi:",
                        "https://doi.org/",
                        "http://doi.org/",
                        "https://dx.doi.org/",
                        "http://dx.doi.org/"))
            if (v.startsWith(prefix)) {
                v = v.substring(prefix.length()).strip();
                break;
            }
        return v.matches("10\\.[0-9]{4,9}/\\S+") ? Optional.of(v) : Optional.empty();
    }
}
