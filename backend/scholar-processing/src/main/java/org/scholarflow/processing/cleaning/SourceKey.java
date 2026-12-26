package org.scholarflow.processing.cleaning;

import java.util.HashSet;
import java.util.Set;
import org.scholarflow.processing.api.NormalizedRecord;
import org.scholarflow.processing.api.NormalizedRecord.IdentifierKind;

/** 在同一来源和成果类型内识别稳定编号。显式范围优先于元数据的默认范围。 */
public record SourceKey(String scope, String value) {
    public static Set<SourceKey> of(NormalizedRecord record) {
        var keys = new HashSet<SourceKey>();
        var metadata = record.source().sourceRecordId().map(Normalization::comparison);
        for (var id : record.identifiers()) {
            if (id.kind() != IdentifierKind.SOURCE_RECORD || id.normalizedValue().isEmpty())
                continue;
            String value = Normalization.comparison(id.normalizedValue().get());
            keys.add(new SourceKey(Normalization.comparison(id.issuingScope()), value));
            metadata = metadata.filter(number -> !number.equals(value));
        }
        metadata.ifPresent(number -> keys.add(new SourceKey("source", number)));
        return Set.copyOf(keys);
    }
}
