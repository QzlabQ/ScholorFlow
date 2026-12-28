package org.scholarflow.search.api;

/** 后台处理已提交的索引事项。须在业务事务之外调用。 */
public interface IndexSync {
    enum Result {
        IDLE,
        DONE,
        OBSOLETE,
        FAILED,
        PAUSED
    }

    /** 每次只领取一个到期事项，没有可领取的事项时返回 IDLE。 */
    Result processNext();

    /** 只读比对当前公开资料与可检索文档，遇到遗漏或过期项时报告异常。 */
    void verify();

    /** 仅由负责人显式发起。新索引核对通过后一次切换三组别名。 */
    void rebuild();
}
