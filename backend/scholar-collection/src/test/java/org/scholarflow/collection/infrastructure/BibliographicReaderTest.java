package org.scholarflow.collection.infrastructure;

import static org.assertj.core.api.Assertions.*;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.scholarflow.collection.api.BibliographicQuery;
import tools.jackson.databind.json.JsonMapper;

class BibliographicReaderTest {
    private static final Instant COLLECTED = Instant.parse("2026-12-26T12:00:00Z");
    private final JsonMapper json = new JsonMapper();

    @Test
    void openAlexBuildsScopedCursorAndPreservesOrderedAuthorsAndInstitutions() {
        var reader = new OpenAlexReader();
        var query =
                new BibliographicQuery(
                        URI.create("https://api.openalex.org/works"),
                        2020,
                        2024,
                        List.of("I1", "I2"),
                        Instant.parse("2024-01-02T00:00:00Z"),
                        Instant.parse("2024-02-01T00:00:00Z"),
                        "next page");
        var uri = reader.request(query);
        var nextPageUri =
                reader.request(
                        new BibliographicQuery(
                                query.endpoint(),
                                query.yearFrom(),
                                query.yearTo(),
                                query.institutionIds(),
                                query.updatedSince(),
                                query.updatedBefore(),
                                "cursor-from-later-page"));
        assertThat(nextPageUri.getRawQuery()).contains("to_updated_date%3A2024-01-31");
        assertThat(uri.toString())
                .contains("from_publication_date%3A2020-01-01")
                .contains("to_publication_date%3A2024-12-31")
                .contains("from_updated_date%3A2024-01-02")
                .contains("to_updated_date%3A2024-01-31")
                .contains("institutions.id%3AI1%7CI2")
                .contains("cursor=next+page");
        var page =
                reader.parse(
                        json.readTree(
                                """
            {"meta":{"next_cursor":"cursor-2"},"results":[{
              "id":"https://openalex.org/W1","title":"Paper One","publication_year":2024,
              "doi":"https://doi.org/10.1000/Test",
              "authorships":[
                {"author":{"display_name":"First","orcid":"https://orcid.org/0000-0001-2345-6789"},
                 "institutions":[{"display_name":"One","country_code":"CN"}]},
                {"author":{"display_name":"Last"},"institutions":[{"display_name":"Two"}]}],
              "concepts":[{"display_name":"Systems","score":0.8}]
            }]}"""),
                        uri,
                        COLLECTED);
        assertThat(page.nextCursor()).contains("cursor-2");
        var record = page.records().getFirst();
        assertThat(record.title()).isEqualTo("Paper One");
        assertThat(record.year()).isEqualTo("2024");
        assertThat(record.authors()).extracting(a -> a.name()).containsExactly("First", "Last");
        assertThat(record.authors().getFirst().institutions()).containsExactly("One");
        assertThat(record.institutions()).extracting(i -> i.name()).containsExactly("One", "Two");
        assertThat(record.identifiers())
                .extracting(i -> i.value())
                .contains("https://openalex.org/W1", "10.1000/test");
        assertThat(record.source().collectedAt()).isEqualTo(COLLECTED);
        assertThat(record.source().sourceRecordId()).isEqualTo("https://openalex.org/W1");
    }

    @Test
    void openAlexSkipsIncompleteRowsAndMissingCursor() {
        var reader = new OpenAlexReader();
        var page =
                reader.parse(
                        json.readTree(
                                "{\"meta\":{\"next_cursor\":null},\"results\":[{}, {\"id\":\"W2\",\"title\":\"No DOI\"}]}"),
                        URI.create("https://api.openalex.org/works?cursor=*"),
                        COLLECTED);
        assertThat(page.records()).hasSize(1);
        assertThat(page.nextCursor()).isEmpty();
        assertThat(page.records().getFirst().identifiers())
                .extracting(i -> i.value())
                .containsExactly("W2");
    }

    @Test
    void openAlexKeepsBibliographicRowsWithoutIdsWithDistinctIdentityAndCursor() {
        var reader = new OpenAlexReader();
        var page =
                reader.parse(
                        json.readTree(
                                """
            {"meta":{"next_cursor":"next"},"results":[
              {"title":"Paper A","doi":"10.1234/abc","publication_year":2023},
              {"id":"W2","title":"Paper B"},
              {"title":"Paper C","doi":"10.5678/def","publication_year":2024},
              {}
            ]} """),
                        URI.create("https://api.openalex.org/works?cursor=*"),
                        COLLECTED);

        assertThat(page.records()).hasSize(3);
        assertThat(page.records())
                .extracting(r -> r.title())
                .containsExactly("Paper A", "Paper B", "Paper C");
        assertThat(page.records().get(0).recordId()).isNotEqualTo(page.records().get(2).recordId());
        assertThat(page.records().get(0).source().sourceRecordId()).isNull();
        assertThat(page.records().get(2).source().sourceRecordId()).isNull();
        assertThat(page.records().get(0).identifiers())
                .extracting(i -> i.value())
                .containsExactly("10.1234/abc");
        assertThat(page.records().get(1).source().sourceRecordId()).isEqualTo("W2");
        assertThat(page.records().get(1).identifiers())
                .extracting(i -> i.value())
                .containsExactly("W2");
        assertThat(page.nextCursor()).contains("next");
    }

    @Test
    void crossrefBuildsEncodedDoiRequestAndKeepsAffiliationOrder() {
        var reader = new CrossrefReader();
        var query =
                new BibliographicQuery(
                        URI.create("https://api.crossref.org/works"),
                        null,
                        null,
                        List.of(),
                        null,
                        null,
                        "https://doi.org/10.1000/SF-01");
        assertThat(reader.request(query).toString()).endsWith("/10.1000%2Fsf-01");
        var page =
                reader.parse(
                        json.readTree(
                                """
            {"message":{"DOI":"10.1000/SF-01","title":["Crossref title"],
              "published":{"date-parts":[[2021,3]]},
              "author":[{"given":"A","family":"One","ORCID":"https://orcid.org/1",
                "affiliation":[{"name":"Lab A"}]},{"family":"Two","affiliation":[{"name":"Lab B"}]}]}}"""),
                        URI.create("https://api.crossref.org/works/10.1000%2Fsf-01"),
                        COLLECTED);
        var record = page.records().getFirst();
        assertThat(record.title()).isEqualTo("Crossref title");
        assertThat(record.year()).isEqualTo("2021");
        assertThat(record.authors()).extracting(a -> a.name()).containsExactly("A One", "Two");
        assertThat(record.institutions())
                .extracting(i -> i.name())
                .containsExactly("Lab A", "Lab B");
        assertThat(record.source().sourceRecordId()).isEqualTo("10.1000/sf-01");
        assertThat(record.source().collectedAt()).isEqualTo(COLLECTED);
        assertThat(page.nextCursor()).isEmpty();
    }

    @Test
    void rejectsUnapprovedEndpointsAndMalformedDoi() {
        var open = new OpenAlexReader();
        assertThatThrownBy(
                        () ->
                                open.request(
                                        new BibliographicQuery(
                                                URI.create("https://evil.invalid/works"),
                                                2020,
                                                null,
                                                List.of(),
                                                null,
                                                null,
                                                null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                new BibliographicQuery(
                                        URI.create("https://api.openalex.org/works"),
                                        null,
                                        null,
                                        List.of(),
                                        Instant.parse("2024-01-01T00:00:00.001Z"),
                                        Instant.parse("2024-02-01T00:00:00Z"),
                                        null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                new BibliographicQuery(
                                        URI.create("https://api.openalex.org/works"),
                                        null,
                                        null,
                                        List.of(),
                                        Instant.parse("2024-01-01T00:00:00Z"),
                                        Instant.parse("2024-02-01T00:00:00.001Z"),
                                        null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                new BibliographicQuery(
                                        URI.create("https://api.openalex.org/works"),
                                        null,
                                        null,
                                        List.of(),
                                        Instant.parse("2024-01-01T00:00:00Z"),
                                        null,
                                        null))
                .isInstanceOf(IllegalArgumentException.class);
        var cross = new CrossrefReader();
        assertThatThrownBy(
                        () ->
                                cross.request(
                                        new BibliographicQuery(
                                                URI.create("https://api.crossref.org/works"),
                                                null,
                                                null,
                                                List.of(),
                                                null,
                                                null,
                                                "not-doi")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                cross.parse(
                                        json.readTree("{\"message\":{}}"),
                                        URI.create("https://api.crossref.org/works/x"),
                                        COLLECTED))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
