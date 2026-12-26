package org.scholarflow.processing.infrastructure;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.processing.api.NormalizedRecord;
import org.scholarflow.processing.api.NormalizedRecord.Domain;
import org.scholarflow.processing.api.RecordMatcher.Affiliation;
import org.scholarflow.processing.api.RecordMatcher.Person;
import org.scholarflow.processing.cleaning.Normalization;
import org.springframework.jdbc.core.simple.JdbcClient;

final class JdbcWorkRelations {
    private final JdbcClient jdbc;

    JdbcWorkRelations(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Person> contributors(UUID work, NormalizedRecord record) {
        var known = new HashMap<String, String>();
        for (var org : record.institutions()) {
            org.normalizedId()
                    .ifPresent(id -> known.put(Normalization.comparison(org.rawName()), id));
        }
        List<Person> people = new ArrayList<>();
        for (var author : record.authors()) {
            UUID contribution =
                    jdbc.sql(
                                    """
                    INSERT INTO contribution(achievement_id,raw_name,position_no)
                    VALUES (?,?,?) RETURNING id
                    """)
                            .params(work, author.rawName(), people.size() + 1)
                            .query(UUID.class)
                            .single();
            var units = new LinkedHashSet<UUID>();
            for (String name : author.institutionNames()) {
                String key = known.get(Normalization.comparison(name));
                institution(key, name).ifPresent(units::add);
            }
            for (UUID unit : units) {
                jdbc.sql(
                                "INSERT INTO contribution_institution(contribution_id,institution_id) VALUES (?,?)")
                        .params(contribution, unit)
                        .update();
            }
            var affiliations =
                    units.stream()
                            .map(id -> new Affiliation(id, Optional.empty(), Optional.empty()))
                            .toList();
            people.add(new Person(contribution, 1, author, affiliations, Set.of(), Set.of()));
        }
        return people;
    }

    private Optional<UUID> institution(String key, String name) {
        // 同一机构的多种署名可能在清洗时已按编号合并。只用已核准且无歧义的别名补查。
        var ids =
                key != null
                        ? jdbc.sql("SELECT id FROM institution WHERE id::text=? OR authority_key=?")
                                .params(key, key)
                                .query(UUID.class)
                                .list()
                        : jdbc.sql(
                                        """
                    SELECT DISTINCT institution_id FROM institution_alias
                     WHERE approved_by IS NOT NULL AND lower(alias)=lower(?)
                    """)
                                .param(name)
                                .query(UUID.class)
                                .list();
        return ids.size() == 1 ? Optional.of(ids.getFirst()) : Optional.empty();
    }

    void assignDomains(UUID work, List<Domain> domains) {
        for (var suggestion : domains) {
            var primary = domain(null, suggestion.primary());
            if (primary.isEmpty()) continue;
            assign(work, primary.get(), suggestion);
            suggestion
                    .secondary()
                    .flatMap(label -> domain(primary.get(), label))
                    .ifPresent(id -> assign(work, id, suggestion));
        }
    }

    private Optional<UUID> domain(UUID parent, String label) {
        var ids =
                jdbc.sql(
                                """
                SELECT id FROM domain WHERE enabled AND parent_id IS NOT DISTINCT FROM ?
                    AND (code=? OR name=?)
                """)
                        .params(parent, label, label)
                        .query(UUID.class)
                        .list();
        return ids.size() == 1 ? Optional.of(ids.getFirst()) : Optional.empty();
    }

    private void assign(UUID work, UUID domain, Domain suggestion) {
        jdbc.sql(
                        """
                INSERT INTO domain_assignment(achievement_id,domain_id,confidence,evidence)
                VALUES (?,?,?,?) ON CONFLICT (achievement_id,domain_id) DO NOTHING
                """)
                .params(work, domain, suggestion.confidence().orElse(null), suggestion.source())
                .update();
    }
}
