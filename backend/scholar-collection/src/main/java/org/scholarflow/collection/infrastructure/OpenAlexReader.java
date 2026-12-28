package org.scholarflow.collection.infrastructure;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.scholarflow.collection.api.*;
import org.scholarflow.processing.api.RawRecord;
import org.scholarflow.processing.api.RawRecord.Author;
import org.scholarflow.processing.api.RawRecord.Institution;
import tools.jackson.databind.JsonNode;

/** OpenAlex 作品读取器。分页只使用响应中的 next_cursor，凭据不进入浏览器响应。 */
public final class OpenAlexReader implements BibliographicReader {
    private static final String SOURCE = "D01 OpenAlex 论文、作者和机构";
    private static final String LICENSE = "自动读取 CC0 书目元数据，排除全文";

    @Override
    public URI request(BibliographicQuery query) {
        if (!query.endpoint().getHost().equalsIgnoreCase("api.openalex.org")
                || !query.endpoint().getPath().replaceAll("/+$", "").equals("/works"))
            throw new IllegalArgumentException("endpoint is not OpenAlex");
        var filters = new ArrayList<String>();
        if (query.yearFrom() != null)
            filters.add("from_publication_date:" + query.yearFrom() + "-01-01");
        if (query.yearTo() != null) filters.add("to_publication_date:" + query.yearTo() + "-12-31");
        if (query.updatedSince() != null) {
            filters.add("from_updated_date:" + query.updatedSince().toString().substring(0, 10));
            filters.add(
                    "to_updated_date:"
                            + query.updatedBefore().minusSeconds(1).toString().substring(0, 10));
        }
        if (!query.institutionIds().isEmpty())
            filters.add("institutions.id:" + String.join("|", query.institutionIds()));
        var params = new ArrayList<String>();
        if (!filters.isEmpty()) params.add("filter=" + enc(String.join(",", filters)));
        params.add("per-page=100");
        params.add("cursor=" + enc(query.cursor() == null ? "*" : query.cursor()));
        return URI.create(query.endpoint() + "?" + String.join("&", params));
    }

    @Override
    public BibliographicPage parse(JsonNode response, URI requestUri, Instant collectedAt) {
        var results = response.path("results");
        if (!results.isArray())
            throw new IllegalArgumentException("OpenAlex results must be an array");
        var records = new ArrayList<RawRecord>();
        for (var item : results) {
            String id = ReaderSupport.text(item, "id");
            var authors = new ArrayList<Author>();
            var institutions = new ArrayList<Institution>();
            for (var authorship : item.path("authorships")) {
                var author = authorship.path("author");
                String name = ReaderSupport.text(author, "display_name");
                if (name.isBlank()) continue;
                var names = new ArrayList<String>();
                for (var institution : authorship.path("institutions")) {
                    String institutionName = ReaderSupport.text(institution, "display_name");
                    if (!institutionName.isBlank()) {
                        names.add(institutionName);
                        institutions.add(
                                new Institution(
                                        institutionName,
                                        ReaderSupport.text(institution, "country_code")));
                    }
                }
                authors.add(new Author(name, ReaderSupport.text(author, "orcid"), names));
            }
            var identifiers = new ArrayList<RawRecord.Identifier>();
            if (!id.isBlank()) identifiers.add(ReaderSupport.sourceIdentifier(id));
            String doi = ReaderSupport.text(item, "doi");
            if (!doi.isBlank())
                NormalizationBridge.doi(doi)
                        .ifPresent(value -> identifiers.add(ReaderSupport.doi(value)));
            var domains = new ArrayList<RawRecord.Domain>();
            for (var concept : item.path("concepts")) {
                String domain = ReaderSupport.text(concept, "display_name");
                if (!domain.isBlank())
                    domains.add(
                            new RawRecord.Domain(
                                    domain,
                                    "OpenAlex",
                                    SOURCE,
                                    concept.path("score").isNumber()
                                            ? concept.path("score").decimalValue()
                                            : null));
            }
            String title = ReaderSupport.text(item, "title");
            String year = ReaderSupport.year(item, "publication_year");
            if (id.isBlank()
                    && title.isBlank()
                    && doi.isBlank()
                    && year.isBlank()
                    && authors.isEmpty()) continue;
            String recordKey = id.isBlank() ? item.toString() : id;
            records.add(
                    new RawRecord(
                            ReaderSupport.id(SOURCE, recordKey),
                            new RawRecord.Source(
                                    SOURCE,
                                    requestUri.toString(),
                                    collectedAt,
                                    LICENSE,
                                    id.isBlank() ? null : id),
                            "paper",
                            title,
                            year,
                            identifiers,
                            authors,
                            institutions,
                            domains,
                            1));
        }
        String cursor = ReaderSupport.text(response.path("meta"), "next_cursor");
        return new BibliographicPage(
                records, cursor.isBlank() ? Optional.empty() : Optional.of(cursor));
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static final class NormalizationBridge {
        static Optional<String> doi(String value) {
            String v = value.strip().toLowerCase(Locale.ROOT);
            if (v.startsWith("https://doi.org/")) v = v.substring(16);
            if (v.startsWith("http://doi.org/")) v = v.substring(15);
            return v.matches("10\\.[0-9]{4,9}/\\S+") ? Optional.of(v) : Optional.empty();
        }
    }
}
