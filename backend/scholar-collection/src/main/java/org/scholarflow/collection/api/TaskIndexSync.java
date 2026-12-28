package org.scholarflow.collection.api;

import java.util.function.BooleanSupplier;

/** 采集批次提交后，同步当前任务产生的检索更新待办。 */
@FunctionalInterface
public interface TaskIndexSync {
    void syncPending(TaskLeases.Lease lease, BooleanSupplier active) throws InterruptedException;

    static TaskIndexSync noop() {
        return (lease, active) -> {};
    }
}
