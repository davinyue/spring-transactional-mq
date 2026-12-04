package org.rdlinux.transactionalmq.core.repository;

/**
 * 批量搬迁历史消息回放发生部分并发抢占时抛出的内部回退信号异常。
 *
 * <p>用于触发当前批保存点回滚并通知上层回退到逐条短事务处理。</p>
 */
public class HistoryReplayBatchFallbackException extends RuntimeException {

    /**
     * 序列化版本号。
     */
    private static final long serialVersionUID = 1L;

    /**
     * 构造历史消息批量回放回退异常。
     *
     * @param message 回退原因说明
     */
    public HistoryReplayBatchFallbackException(String message) {
        super(message);
    }
}
