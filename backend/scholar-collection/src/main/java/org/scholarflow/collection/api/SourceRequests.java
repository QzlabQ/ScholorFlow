package org.scholarflow.collection.api;

import java.time.Instant;

/** 访问来源前取得一次请求许可。等待后须重新申请。 */
public interface SourceRequests {
    sealed interface Decision permits Ready, WaitUntil, Stop {}

    record Ready() implements Decision {}

    record WaitUntil(Instant at) implements Decision {}

    record Stop() implements Decision {}

    Decision beforeRequest(TaskLeases.Lease lease);

    void afterRequest(TaskLeases.Lease lease);
}
