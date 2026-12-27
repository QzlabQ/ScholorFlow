package org.scholarflow.collection.api;

import java.util.Optional;
import java.util.UUID;

public interface OriginalRecords {
    Optional<OriginalRecord> get(UUID recordId);
}
