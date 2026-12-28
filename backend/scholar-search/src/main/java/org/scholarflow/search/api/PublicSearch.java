package org.scholarflow.search.api;

import java.util.Optional;
import tools.jackson.databind.node.ObjectNode;

public interface PublicSearch {
    /** 凭据失效或条件不符时返回 empty，正常的空页仍有总数和分组。 */
    Optional<ObjectNode> page(SearchRequest request);
}
