package org.scholarflow.collection.api;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.UUID;
import org.scholarflow.common.api.RequestContext;

/** 来源导入文件的持久化入口。上传人与来源权限由调用方先核实。 */
public interface ImportFiles {
    ImportFile save(
            RequestContext context,
            UUID sourceId,
            UUID uploaderId,
            String kind,
            long sizeBytes,
            InputStream content)
            throws IOException;

    Optional<ImportFile> get(UUID sourceId, UUID importId);
}
