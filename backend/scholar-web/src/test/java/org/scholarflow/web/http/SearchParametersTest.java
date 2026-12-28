package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.*;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.scholarflow.search.api.IndexKind;
import org.scholarflow.search.api.SearchRequest.*;

class SearchParametersTest {
    @Test
    void defaultsAndCanonicalConditions() {
        var empty = SearchParameters.parse(Map.of());
        assertThat(empty.entityType()).isEqualTo(IndexKind.ACHIEVEMENT);
        assertThat(empty.sort()).isEqualTo(Sort.relevance);
        assertThat(empty.q()).isEmpty();
        assertThat(empty.hasWorkFilters()).isFalse();
        assertThat(empty.page()).isOne();
        assertThat(empty.pageSize()).isEqualTo(20);

        UUID domain = UUID.randomUUID(),
                school = UUID.randomUUID(),
                author = UUID.randomUUID(),
                snapshot = UUID.randomUUID();
        var request =
                SearchParameters.parse(
                        Map.ofEntries(
                                Map.entry("q", new String[] {"  CAFE\u0301\t  研究  "}),
                                Map.entry("entity_type", new String[] {"scholar"}),
                                Map.entry("type", new String[] {"paper", "project"}),
                                Map.entry("year_from", new String[] {"2020"}),
                                Map.entry("year_to", new String[] {"2025"}),
                                Map.entry("domain_id", new String[] {domain.toString()}),
                                Map.entry("institution_id", new String[] {school.toString()}),
                                Map.entry("author_id", new String[] {author.toString()}),
                                Map.entry("sort", new String[] {"year_desc"}),
                                Map.entry("page", new String[] {"2"}),
                                Map.entry("page_size", new String[] {"11"}),
                                Map.entry("snapshot_token", new String[] {snapshot.toString()})));
        assertThat(request.q()).isEqualTo("café 研究");
        assertThat(request.entityType()).isEqualTo(IndexKind.SCHOLAR);
        assertThat(request.types()).containsExactlyInAnyOrder(WorkType.paper, WorkType.project);
        assertThat(request.yearFrom()).isEqualTo(2020);
        assertThat(request.yearTo()).isEqualTo(2025);
        assertThat(request.domainIds()).containsExactly(domain);
        assertThat(request.institutionIds()).containsExactly(school);
        assertThat(request.authorIds()).containsExactly(author);
        assertThat(request.sort()).isEqualTo(Sort.year_desc);
        assertThat(request.page()).isEqualTo(2);
        assertThat(request.pageSize()).isEqualTo(11);
        assertThat(request.snapshotToken()).isEqualTo(snapshot);
        assertThat(request.toString()).doesNotContain("café", snapshot.toString());
    }

    @Test
    void rejectsInvalidFiltersBeforeContactingSearch() {
        String id = "abcd1234-4321-4321-4321-000000000001";
        for (var bad :
                java.util.List.of(
                        Map.of(
                                "author_id",
                                new String[] {id, id.toUpperCase(java.util.Locale.ROOT)}),
                        Map.of("sort", new String[] {"unknown"}),
                        Map.of("page", new String[] {"2"}),
                        Map.of("page_size", new String[] {"101"}),
                        Map.of("q", new String[] {"a" + (char) 0}),
                        Map.of(
                                "year_from",
                                new String[] {"2025"},
                                "year_to",
                                new String[] {"2022"}))) {
            assertThatThrownBy(() -> SearchParameters.parse(bad)).isInstanceOf(ApiFailure.class);
        }
    }
}
