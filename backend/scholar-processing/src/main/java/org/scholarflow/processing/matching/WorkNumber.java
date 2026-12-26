package org.scholarflow.processing.matching;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import org.scholarflow.processing.api.AchievementType;
import org.scholarflow.processing.api.NormalizedRecord;
import org.scholarflow.processing.api.NormalizedRecord.IdentifierKind;
import org.scholarflow.processing.cleaning.Normalization;

/** 详情表只能采用一项无歧义的有效编号。其他原值保留在比对证据和来源原件中。 */
public record WorkNumber(
        String scope, Integer awardYear, String number, List<String> comparisonNumbers) {
    public static IdentifierKind kind(AchievementType type) {
        return switch (type) {
            case PAPER -> IdentifierKind.DOI;
            case PROJECT -> IdentifierKind.PROJECT_APPROVAL;
            case PATENT -> IdentifierKind.PATENT_APPLICATION;
            case AWARD -> IdentifierKind.AWARD;
        };
    }

    public static WorkNumber of(NormalizedRecord record) {
        var kind = kind(record.type());
        var ids = record.identifiers().stream().filter(id -> id.kind() == kind).toList();
        List<WorkIdentifiers.Key> keys =
                WorkIdentifiers.keys(record, new HashSet<>()).stream()
                        .filter(k -> k.kind() == kind)
                        .toList();
        var key = keys.size() == 1 ? keys.getFirst() : null;
        String scope =
                key != null
                        ? key.scope()
                        : ids.size() == 1
                                ? Normalization.comparison(ids.getFirst().issuingScope())
                                : "unknown";
        Integer year = record.year();
        if (kind == IdentifierKind.AWARD && scope.matches(".*/[0-9]{4}")) {
            int slash = scope.lastIndexOf('/');
            if (key != null) year = Integer.valueOf(scope.substring(slash + 1));
            scope = scope.substring(0, slash).strip();
        }
        if (kind == IdentifierKind.PATENT_APPLICATION) scope = scope.toUpperCase(Locale.ROOT);
        return new WorkNumber(
                scope.isBlank() ? "unknown" : scope,
                year,
                key == null ? null : key.value(),
                keys.stream().map(WorkIdentifiers.Key::value).distinct().toList());
    }
}
