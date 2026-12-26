package org.scholarflow.processing.infrastructure;

import java.util.List;
import java.util.Set;
import org.scholarflow.processing.api.AchievementType;
import org.scholarflow.processing.api.NormalizedRecord.Author;
import org.scholarflow.processing.api.NormalizedRecord.Domain;
import org.scholarflow.processing.api.NormalizedRecord.Identifier;
import org.scholarflow.processing.api.NormalizedRecord.Institution;
import org.scholarflow.processing.api.ProcessingResult;
import org.scholarflow.processing.cleaning.SourceKey;

/** 原件比对依据。来源网址、许可和存储引用仍从原件表的专用列读取。 */
record MatchInput(
        String ruleVersion,
        AchievementType type,
        String title,
        Integer year,
        Set<SourceKey> sourceKeys,
        List<Identifier> identifiers,
        List<Author> authors,
        List<Institution> institutions,
        List<Domain> domains) {
    static MatchInput from(ProcessingResult row) {
        var r = row.normalizedRecord();
        return new MatchInput(
                row.ruleVersion(),
                r.type(),
                r.title(),
                r.year(),
                SourceKey.of(r),
                r.identifiers(),
                r.authors(),
                r.institutions(),
                r.domains());
    }
}
