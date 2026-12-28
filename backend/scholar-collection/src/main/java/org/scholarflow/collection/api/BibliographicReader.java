package org.scholarflow.collection.api;

import java.net.URI;
import java.time.Instant;
import tools.jackson.databind.JsonNode;

/** 只解析获准来源的公开书目响应，网络访问由 SourceHttpClient 负责。 */
public interface BibliographicReader {
    URI request(BibliographicQuery query);

    BibliographicPage parse(JsonNode response, URI requestUri, Instant collectedAt);
}
