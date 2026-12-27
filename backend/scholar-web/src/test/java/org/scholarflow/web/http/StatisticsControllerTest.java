package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.scholarflow.statistics.api.StatisticsQuery;
import org.scholarflow.statistics.api.StatisticsQuery.AchievementType;
import org.scholarflow.statistics.api.StatisticsQuery.Dimension;
import org.scholarflow.statistics.api.StatisticsQuery.DomainMode;
import org.scholarflow.statistics.api.StatisticsQuery.Metric;
import org.scholarflow.statistics.api.StatisticsResult;
import org.scholarflow.statistics.api.StatisticsResult.Coverage;
import org.scholarflow.statistics.api.StatisticsResult.DimensionValue;
import org.scholarflow.statistics.api.StatisticsResult.Group;
import org.scholarflow.statistics.api.StatisticsService;
import org.scholarflow.statistics.application.PublicStatisticsService;
import org.scholarflow.statistics.application.StatisticsRepository;
import org.scholarflow.statistics.domain.PublicWork;
import org.scholarflow.statistics.domain.StatisticsSnapshot;
import org.springframework.mock.web.MockHttpServletRequest;

class StatisticsControllerTest {
    private static final UUID DOMAIN = UUID.fromString("00000000-0000-4000-8000-000000001001");
    private static final Instant NOW = Instant.parse("2026-12-25T00:00:00Z");

    @Test
    void parsesRepeatedFiltersAndBuildsOpenApiResponse() {
        AtomicReference<StatisticsQuery> captured = new AtomicReference<>();
        StatisticsService service =
                query -> {
                    captured.set(query);
                    return new StatisticsResult(
                            41,
                            NOW,
                            NOW,
                            "按公开成果编号去重",
                            2,
                            2,
                            0,
                            query,
                            List.of(
                                    new Group(
                                            List.of(
                                                    new DimensionValue(
                                                            Dimension.YEAR, "2025", "2025 年")),
                                            null,
                                            Coverage.UNKNOWN,
                                            false)));
                };
        StatisticsController controller = new StatisticsController(service);
        MockHttpServletRequest request = request();

        Map<String, Object> response = controller.statistics(request);

        assertThat(captured.get().metric()).isEqualTo(Metric.SCHOLAR_COUNT);
        assertThat(captured.get().dimensions()).containsExactly(Dimension.YEAR);
        assertThat(captured.get().domainMode()).isEqualTo(DomainMode.TAGS);
        assertThat(captured.get().yearFrom()).isEqualTo(2021);
        assertThat(captured.get().yearTo()).isEqualTo(2025);
        assertThat(captured.get().types()).containsExactly(AchievementType.PAPER);
        assertThat(captured.get().domainIds()).containsExactly(DOMAIN);
        assertThat(response)
                .containsEntry("sample_count", 2)
                .containsEntry("data_version", 41L)
                .containsEntry("total", 2)
                .containsEntry("unassigned_count", 0);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> groups = (List<Map<String, Object>>) response.get("groups");
        assertThat(groups)
                .singleElement()
                .satisfies(
                        group -> {
                            assertThat(group).containsEntry("count", null);
                            assertThat(group).containsEntry("coverage", "unknown");
                            assertThat(group).containsEntry("low_sample", false);
                        });
    }

    @Test
    void rejectsMissingUnknownAndDuplicateParameters() {
        StatisticsController controller =
                new StatisticsController(
                        query -> {
                            throw new AssertionError("service should not be called");
                        });

        MockHttpServletRequest missingDimensions =
                new MockHttpServletRequest("GET", "/api/v1/statistics");
        assertThatThrownBy(() -> controller.statistics(missingDimensions))
                .isInstanceOf(ApiFailure.class);

        MockHttpServletRequest unknown = new MockHttpServletRequest("GET", "/api/v1/statistics");
        unknown.addParameter("dimensions", "year");
        unknown.addParameter("unexpected", "value");
        assertThatThrownBy(() -> controller.statistics(unknown)).isInstanceOf(ApiFailure.class);

        MockHttpServletRequest duplicate = new MockHttpServletRequest("GET", "/api/v1/statistics");
        duplicate.addParameter("dimensions", "year");
        duplicate.addParameter("dimensions", "year");
        assertThatThrownBy(() -> controller.statistics(duplicate)).isInstanceOf(ApiFailure.class);
    }

    @Test
    void returnsInstitutionGroupsForNamesLongerThanApiLimit() {
        UUID institution = UUID.fromString("00000000-0000-4000-8000-000000002001");
        PublicWork work =
                new PublicWork(
                        UUID.fromString("00000000-0000-4000-8000-000000004001"),
                        AchievementType.PAPER,
                        2025,
                        NOW,
                        Set.of(),
                        Optional.empty(),
                        Set.of(institution),
                        Set.of());
        StatisticsSnapshot snapshot =
                new StatisticsSnapshot(
                        41,
                        NOW,
                        List.of(work),
                        Map.of(),
                        Map.of(institution, "校".repeat(201)),
                        Map.of());
        StatisticsRepository repository =
                new StatisticsRepository() {
                    @Override
                    public long currentPublicVersion() {
                        return snapshot.dataVersion();
                    }

                    @Override
                    public StatisticsSnapshot load(StatisticsQuery query) {
                        return snapshot;
                    }
                };
        StatisticsService service =
                new PublicStatisticsService(repository, Clock.fixed(NOW, ZoneOffset.UTC));
        StatisticsController controller = new StatisticsController(service);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/statistics");
        request.addParameter("metric", "achievement_count");
        request.addParameter("dimensions", "institution");
        request.addParameter("domain_mode", "primary");

        Map<String, Object> response = controller.statistics(request);

        assertThat(response).containsEntry("sample_count", 1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> groups = (List<Map<String, Object>>) response.get("groups");
        assertThat(groups)
                .singleElement()
                .satisfies(
                        group -> {
                            @SuppressWarnings("unchecked")
                            List<Map<String, Object>> values =
                                    (List<Map<String, Object>>) group.get("values");
                            assertThat(values)
                                    .singleElement()
                                    .satisfies(
                                            value ->
                                                    assertThat(value)
                                                            .containsEntry(
                                                                    "key", institution.toString())
                                                            .containsEntry(
                                                                    "label",
                                                                    "校".repeat(199) + "…"));
                            assertThat(group).containsEntry("count", 1L);
                        });
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/statistics");
        request.addParameter("year_from", "2021");
        request.addParameter("year_to", "2025");
        request.addParameter("type", "paper");
        request.addParameter("domain_id", DOMAIN.toString());
        request.addParameter("metric", "scholar_count");
        request.addParameter("dimensions", "year");
        request.addParameter("domain_mode", "tags");
        return request;
    }
}
