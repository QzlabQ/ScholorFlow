package org.scholarflow.collection.api;

/** 读取程序向调度器报告可分类的来源失败，不携带响应正文。 */
public final class CollectionFailure extends RuntimeException {
    private final TaskLeases.Failure failure;

    public CollectionFailure(TaskLeases.Failure failure) {
        super(failure.kind().name());
        this.failure = failure;
    }

    public TaskLeases.Failure failure() {
        return failure;
    }
}
