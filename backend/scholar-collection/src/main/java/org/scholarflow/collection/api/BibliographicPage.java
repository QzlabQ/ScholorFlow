package org.scholarflow.collection.api;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.scholarflow.processing.api.RawRecord;

/** 一页已解析的公开书目和下一页游标。 */
public record BibliographicPage(List<RawRecord> records, Optional<String> nextCursor) {
    public BibliographicPage {
        records = List.copyOf(Objects.requireNonNull(records));
        nextCursor = Objects.requireNonNull(nextCursor);
        nextCursor.ifPresent(
                value -> {
                    if (value.isBlank()) throw new IllegalArgumentException("blank cursor");
                });
    }
}
