package org.scholarflow.processing.matching;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.scholarflow.processing.api.NormalizedRecord;
import org.scholarflow.processing.api.NormalizedRecord.Identifier;
import org.scholarflow.processing.api.NormalizedRecord.IdentifierKind;
import org.scholarflow.processing.api.ProcessingExamples;

class WorkNumberTest {
    @Test
    void keepsAmbiguousNumbersForComparisonOnly() {
        var r = ProcessingExamples.paper().normalizedRecord();
        var first =
                new Identifier(IdentifierKind.DOI, "doi", "10.9999/a", Optional.of("10.9999/a"));
        var second =
                new Identifier(IdentifierKind.DOI, "doi", "10.9999/b", Optional.of("10.9999/b"));
        var number = WorkNumber.of(replace(r, List.of(first, second), 2025));
        assertThat(number.number()).isNull();
        assertThat(number.comparisonNumbers()).containsExactlyInAnyOrder("10.9999/a", "10.9999/b");
        assertThat(WorkNumber.of(replace(r, List.of(), null)).number()).isNull();
    }

    @Test
    void usesTheDirectoryYearOnlyWhenConsistent() {
        var award = ProcessingExamples.award().normalizedRecord();
        var missing = WorkNumber.of(replace(award, award.identifiers(), null));
        assertThat(missing.awardYear()).isEqualTo(2025);
        assertThat(missing.scope()).isEqualTo("模拟计算机学会");
        var conflict = WorkNumber.of(replace(award, award.identifiers(), 2024));
        assertThat(conflict.number()).isNull();
        assertThat(conflict.comparisonNumbers()).isEmpty();
        var unknown = new Identifier(IdentifierKind.AWARD, "unknown", "ABC", Optional.of("abc"));
        assertThat(WorkNumber.of(replace(award, List.of(unknown), 2025)).number()).isNull();
    }

    private NormalizedRecord replace(NormalizedRecord r, List<Identifier> ids, Integer year) {
        return new NormalizedRecord(
                r.recordId(),
                r.type(),
                r.title(),
                r.titleNormalized(),
                year,
                ids,
                r.authors(),
                r.institutions(),
                r.domains(),
                r.source(),
                0);
    }
}
