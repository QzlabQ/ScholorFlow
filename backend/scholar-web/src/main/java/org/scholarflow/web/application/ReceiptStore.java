package org.scholarflow.web.application;

import java.util.Optional;
import org.scholarflow.web.application.WriteReceipts.Request;
import org.scholarflow.web.application.WriteReceipts.Result;

/** 在业务事务内按提交主体、操作和请求键读写回执。 */
public interface ReceiptStore {
    record Entry(String digest, Result result) {}

    boolean tryLock(String businessKey);

    Optional<Entry> find(String principal, Request request);

    void begin(String principal, Request request, String digest);

    void finish(String principal, Request request, Result result);
}
