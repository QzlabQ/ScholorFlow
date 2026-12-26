package org.scholarflow.collection.api;

import java.util.List;

/** 来源列表分页结果。 */
public record SourcePage(
        List<SourceConfig> items, long total, int page, int pageSize, boolean hasNext) {
    public SourcePage {
        items = List.copyOf(items);
    }
}
