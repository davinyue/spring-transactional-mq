package org.rdlinux.transactionalmq.core.repository;

import org.rdlinux.transactionalmq.api.model.MessageReplayRequest;
import org.rdlinux.transactionalmq.core.model.TransactionalMessageRecord;

import java.util.Date;
import java.util.List;

/**
 * 事务消息仓储 SPI
 */
public interface TransactionalMessageRepository {

    /**
     * 保存事务消息记录
     *
     * @param record 消息记录
     * @return 持久化后的消息记录
     */
    TransactionalMessageRecord save(TransactionalMessageRecord record);

    /**
     * 原子保存消费重试记录
     *
     * <p>默认实现用于兼容自定义仓储；正式仓储应通过数据库唯一约束实现原子去重</p>
     *
     * @param record 消费重试记录
     */
    default void saveConsumeRetry(TransactionalMessageRecord record) {
        this.save(record);
    }

    /**
     * 将停止重试的死信记录直接保存到事务消息历史表
     *
     * <p>默认实现用于兼容已有自定义仓储，但会拒绝确认死信；自定义仓储必须实现历史表持久化，
     * 不能将死信回写到事务消息主表。</p>
     *
     * @param record 死信记录
     */
    default void saveDeadConsumeRetry(TransactionalMessageRecord record) {
        throw new UnsupportedOperationException("dead consume retry history storage is not supported");
    }

    /**
     * 查询待派发候选消息
     *
     * <p>实现应按 {@code next_dispatch_time ASC, send_order ASC, id ASC} 顺序返回到期候选记录</p>
     *
     * @param limit 查询条数
     * @return 待派发候选消息列表
     */
    List<TransactionalMessageRecord> findDispatchCandidates(int limit);

    /**
     * 查询最近一条待派发消息的未来派发时间
     *
     * <p>默认实现返回 {@code null}，自定义仓储可覆盖该方法启用到期时间唤醒</p>
     *
     * @return 最近的未来派发时间；没有未来待派发消息时返回 {@code null}
     */
    default Date findNextDispatchTime() {
        return null;
    }

    /**
     * 尝试抢占单条待派发消息
     *
     * @param record 消息记录
     * @return 抢占成功后的消息记录；返回 {@code null} 表示已被其它线程抢占
     */
    TransactionalMessageRecord claimDispatchMessage(TransactionalMessageRecord record);

    /**
     * 批量标记消息派发成功
     *
     * <p>在单事务内更新多行状态时，实现应按主键升序更新以避免并发加锁死锁</p>
     *
     * @param records 消息记录
     */
    void markDispatchSuccess(List<TransactionalMessageRecord> records);

    /**
     * 批量标记消息派发失败
     *
     * <p>在单事务内更新多行状态时，实现应按主键升序更新以避免并发加锁死锁</p>
     *
     * @param records 消息记录
     */
    void markDispatchFailed(List<TransactionalMessageRecord> records);

    /**
     * 查询待归档的成功消息
     *
     * @param cleanupBefore 清理阈值时间
     * @param limit         最大读取条数
     * @return 成功消息候选列表
     */
    List<TransactionalMessageRecord> findSuccessCleanupCandidates(Date cleanupBefore, int limit);

    /**
     * 归档并删除单条已发送成功的事务消息主表记录
     *
     * @param record        成功消息记录
     * @param cleanupBefore 清理阈值时间
     * @return 归档并删除条数
     */
    int archiveSuccessMessage(TransactionalMessageRecord record, Date cleanupBefore);

    /**
     * 按复合游标分批查询待回放的成功消息候选标识
     *
     * <p>候选记录按更新时间升序、主键升序排列，至少需填充 {@code id}、{@code updateTime}、
     * {@code sendOrder}、{@code destination} 与 {@code route}</p>
     *
     * @param request         回放请求条件
     * @param afterUpdateTime 上一批最后一条记录的更新时间；首批查询时为 {@code null}
     * @param afterId         上一批最后一条记录的主键；首批查询时为 {@code null}
     * @param limit           最大读取条数
     * @return 待回放消息候选列表
     */
    List<TransactionalMessageRecord> findReplayCandidates(MessageReplayRequest request, Date afterUpdateTime,
                                                          String afterId, int limit);

    /**
     * 批量将仍处于发送成功状态的消息重置为待派发状态
     *
     * <p>仅在主键匹配且记录仍为 {@code SUCCESS} 时重置为初始状态。若候选读取后消息被另一次
     * 回放重发，本次操作可能再次回放它，消费端幂等用于拦截重复消费。重置时保留原有
     * {@code update_time} 作为 {@code next_dispatch_time}，并刷新 {@code update_time}</p>
     *
     * @param ids              待重置消息主键列表
     * @param nextDispatchTime 缺失原更新时间时的兜底派发时间
     * @return 实际重置成功的记录条数
     */
    int resetMessagesForReplay(List<String> ids, Date nextDispatchTime);

    /**
     * 按复合游标分批查询可从历史表回迁到主表的已发送成功消息候选记录
     *
     * <p>查询严格限定历史表中 {@code message_status = SUCCESS}（排除死信），并过滤主表中已存在
     * 相同主键或唯一键 {@code (original_message_id, retry_count)} 的记录；候选记录按更新时间升序、
     * 主键升序排列，需返回搬迁主表所需的完整字段</p>
     *
     * @param request         回放请求条件
     * @param afterUpdateTime 上一批最后一条记录的更新时间；首批查询时为 {@code null}
     * @param afterId         上一批最后一条记录的主键；首批查询时为 {@code null}
     * @param limit           最大读取条数
     * @return 待搬迁的历史表消息候选列表
     */
    List<TransactionalMessageRecord> findHistoryReplayCandidates(MessageReplayRequest request, Date afterUpdateTime,
                                                                 String afterId, int limit);

    /**
     * 批量将历史表中的已发送成功消息回迁到主表并重置为待派发状态
     *
     * <p>回迁后的主表记录优先保留原历史记录的 {@code updateTime} 作为 {@code nextDispatchTime}
     * 以还原原始投递顺序，仅当原 {@code updateTime} 为空时使用 {@code nextDispatchTime} 兜底；
     * 当部分记录已被并发回放抢占时，实现应通过保存点完整回滚当前批删除并抛出
     * {@link HistoryReplayBatchFallbackException}，由上层回退到逐条处理</p>
     *
     * @param records          待回迁的历史消息记录列表
     * @param nextDispatchTime 原更新时间为空时的兜底派发时间
     * @return 实际回迁成功的记录条数
     */
    int restoreHistoryMessagesForReplayBatch(List<TransactionalMessageRecord> records, Date nextDispatchTime);

    /**
     * 单条将历史表中的已发送成功消息回迁到主表并重置为待派发状态
     *
     * <p>回迁后的主表记录优先保留原历史记录的 {@code updateTime} 作为 {@code nextDispatchTime}，
     * 仅当原 {@code updateTime} 为空时使用 {@code nextDispatchTime} 兜底</p>
     *
     * @param record           待回迁的历史消息记录
     * @param nextDispatchTime 原更新时间为空时的兜底派发时间
     * @return 实际回迁成功的记录条数（1 表示成功，0 表示已被并发抢占）
     */
    int restoreHistoryMessageForReplay(TransactionalMessageRecord record, Date nextDispatchTime);
}
