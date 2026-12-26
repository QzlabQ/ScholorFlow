package org.scholarflow.processing.infrastructure;

import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.processing.api.AchievementType;
import org.scholarflow.processing.api.NormalizedRecord;
import org.scholarflow.processing.api.NormalizedRecord.Author;
import org.scholarflow.processing.api.NormalizedRecord.Identifier;
import org.scholarflow.processing.api.NormalizedRecord.Institution;
import org.scholarflow.processing.api.RecordMatcher.Affiliation;
import org.scholarflow.processing.api.RecordMatcher.Person;
import org.scholarflow.processing.api.RecordMatcher.Venue;
import org.scholarflow.processing.api.RecordMatcher.Work;
import org.scholarflow.processing.api.SourceMetadata;
import org.scholarflow.processing.cleaning.Normalization;
import org.scholarflow.processing.matching.MatchingService;
import org.scholarflow.processing.matching.WorkNumber;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/** 先从正式库选出可能匹配的记录。强标识不受年份和题名限制，排序及阈值由匹配服务判断。 */
final class JdbcMatchPool {
    private final JdbcClient jdbc;
    private final JsonMapper json;

    JdbcMatchPool(JdbcClient jdbc, JsonMapper json) {
        this.json = json;
        this.jdbc = jdbc;
    }

    List<Work> works(Work input, WorkNumber number) {
        var r = input.record();
        String[] numbers = number.comparisonNumbers().toArray(String[]::new);
        var patterns =
                MatchingService.titlePairs(r.titleNormalized()).stream()
                        .map(
                                pair ->
                                        "%"
                                                + pair.replace("\\", "\\\\")
                                                        .replace("%", "\\%")
                                                        .replace("_", "\\_")
                                                + "%")
                        .toArray(String[]::new);
        return jdbc.sql(
                        """
                SELECT a.id,a.record_version,a.title,a.title_normalized,a.year,a.primary_source_id,
                       s.source_name,r.source_url,r.collected_at,r.license_note,r.source_record_id,
                       CASE WHEN a.record_version=1 THEN r.match_input END AS input,
                       p.venue,coalesce(p.doi,t.application_no,j.approval_no,w.award_no) AS number,
                       coalesce(t.country_code,j.funder,concat_ws('/',w.issuer,w.award_year)) AS scope,
                       CASE WHEN a.record_version>1 OR r.match_input IS NULL THEN ARRAY(SELECT c.raw_name FROM contribution c WHERE c.achievement_id=a.id
                             ORDER BY c.position_no,c.id) END AS names,
                       CASE WHEN a.record_version>1 OR r.match_input IS NULL THEN ARRAY(SELECT DISTINCT i.name FROM contribution c
                             JOIN contribution_institution ci ON ci.contribution_id=c.id
                             JOIN institution i ON i.id=ci.institution_id
                             WHERE c.achievement_id=a.id) END AS institutions
                  FROM achievement a JOIN source_record r ON r.id=a.primary_source_id
                  JOIN data_source s ON s.id=r.source_id
                  LEFT JOIN paper p ON p.achievement_id=a.id
                  LEFT JOIN patent t ON t.achievement_id=a.id
                  LEFT JOIN research_project j ON j.achievement_id=a.id
                  LEFT JOIN award w ON w.achievement_id=a.id
                 WHERE a.type=? AND a.id<>? AND (
                    lower(coalesce(p.doi,t.application_no,j.approval_no,w.award_no))=ANY(?)
                    OR (a.record_version=1 AND cardinality(?::text[])>0 AND EXISTS (
                        SELECT FROM jsonb_array_elements(r.match_input->'identifiers') AS i
                        WHERE i->>'normalizedValue'=ANY(?)))
                    OR ((?::int IS NULL OR a.year IS NULL OR abs(a.year-?)<=1)
                        AND a.title_normalized LIKE ANY(?)))
                """)
                .params(
                        r.type().value(),
                        input.id(),
                        numbers,
                        numbers,
                        numbers,
                        r.year(),
                        r.year(),
                        patterns)
                .query((rs, n) -> work(rs, r.type()))
                .list();
    }

    private Work work(ResultSet rs, AchievementType type) throws SQLException {
        var source =
                new SourceMetadata(
                        rs.getString("source_name"),
                        URI.create(rs.getString("source_url")),
                        rs.getTimestamp("collected_at").toInstant(),
                        rs.getString("license_note"),
                        Optional.ofNullable(rs.getString("source_record_id")));
        // 首版保留原件中的未核准机构、原始署名及暂未采用的标识。修订后按正式资料重新比对。
        String snapshot = rs.getString("input");
        MatchInput input = snapshot == null ? null : json.readValue(snapshot, MatchInput.class);
        var authors =
                input != null
                        ? input.authors()
                        : Arrays.stream((String[]) rs.getArray("names").getArray())
                                .map(name -> author(name, null))
                                .toList();
        var institutions =
                input != null
                        ? input.institutions()
                        : Arrays.stream((String[]) rs.getArray("institutions").getArray())
                                .map(
                                        name ->
                                                new Institution(
                                                        name,
                                                        Normalization.comparison(name),
                                                        Optional.empty(),
                                                        Optional.empty()))
                                .toList();
        String scope = type == AchievementType.PAPER ? "doi" : rs.getString("scope");
        var ids =
                input != null
                        ? input.identifiers()
                        : Optional.ofNullable(rs.getString("number")).stream()
                                .map(
                                        number ->
                                                new Identifier(
                                                        WorkNumber.kind(type),
                                                        scope,
                                                        number,
                                                        type == AchievementType.PAPER
                                                                ? Normalization.doi(number)
                                                                : Optional.of(
                                                                        Normalization.comparison(
                                                                                number))))
                                .toList();
        var record =
                new NormalizedRecord(
                        rs.getObject("primary_source_id", UUID.class),
                        type,
                        rs.getString("title"),
                        rs.getString("title_normalized"),
                        rs.getObject("year", Integer.class),
                        ids,
                        authors,
                        institutions,
                        input == null ? List.of() : input.domains(),
                        source,
                        rs.getLong("record_version"));
        return new Work(
                rs.getObject("id", UUID.class),
                record,
                Optional.ofNullable(rs.getString("venue"))
                        .filter(v -> !v.isBlank())
                        .map(v -> new Venue(Normalization.comparison(v), Optional.empty())));
    }

    List<Person> scholars(Author byline) {
        // 姓名按清洗规则预筛，最终由匹配服务核对。任职和学者版本使用同一个语句快照。
        return jdbc.sql(
                        """
                SELECT s.id,s.version,s.name,s.orcid,
                       coalesce((SELECT jsonb_agg(jsonb_build_object('institutionId',a.institution_id,
                                   'start',a.start_on,'end',a.end_on) ORDER BY a.id)
                                 FROM affiliation a WHERE a.scholar_id=s.id),'[]') AS affiliations
                FROM scholar s
                WHERE s.orcid=? OR
                    replace(replace(lower(btrim(regexp_replace(normalize(s.name,NFKC),
                        '[[:space:]]+', ' ', 'g'))),'ß','ss'),'ς','σ')=?
                """)
                .params(byline.orcid().orElse(null), byline.normalizedName())
                .query(
                        (rs, n) ->
                                new Person(
                                        rs.getObject("id", UUID.class),
                                        rs.getLong("version"),
                                        author(rs.getString("name"), rs.getString("orcid")),
                                        List.of(
                                                json.readValue(
                                                        rs.getString("affiliations"),
                                                        Affiliation[].class)),
                                        Set.of(),
                                        Set.of()))
                .list();
    }

    private static Author author(String name, String orcid) {
        return new Author(
                name, Normalization.comparison(name), Optional.ofNullable(orcid), List.of());
    }
}
