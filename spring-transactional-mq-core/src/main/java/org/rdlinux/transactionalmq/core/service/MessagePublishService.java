package org.rdlinux.transactionalmq.core.service;

import lombok.extern.slf4j.Slf4j;
import org.rdlinux.transactionalmq.api.model.ConsumeContext;
import org.rdlinux.transactionalmq.api.model.MessageReplayRequest;
import org.rdlinux.transactionalmq.api.model.TransactionalMessage;
import org.rdlinux.transactionalmq.api.producer.TransactionalMessageSender;
import org.rdlinux.transactionalmq.api.serialize.MessagePayloadSerializer;
import org.rdlinux.transactionalmq.common.enums.MessageStatus;
import org.rdlinux.transactionalmq.common.enums.MqType;
import org.rdlinux.transactionalmq.common.id.ObjectIdGenerator;
import org.rdlinux.transactionalmq.core.model.TransactionalMessageRecord;
import org.rdlinux.transactionalmq.core.mq.MqProducerRouter;
import org.rdlinux.transactionalmq.core.repository.HistoryReplayBatchFallbackException;
import org.rdlinux.transactionalmq.core.repository.TransactionalMessageRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;

/**
 * 事务消息发布服务骨架
 */
@Slf4j
public class MessagePublishService implements TransactionalMessageSender {

    /**
     * 失败信息最大长度
     */
    private static final int MAX_ERROR_LENGTH = 1000;

    /**
     * 单批主表回放查询与重置条数
     */
    private static final int REPLAY_BATCH_SIZE = 500;

    /**
     * 单批历史表回放查询与搬迁条数
     */
    private static final int HISTORY_REPLAY_BATCH_SIZE = 200;

    /**
     * 事务消息仓储
     */
    private final TransactionalMessageRepository transactionalMessageRepository;
    /**
     * 消息负载序列化器
     */
    private final MessagePayloadSerializer messagePayloadSerializer;
    /**
     * 派发线程唤醒器
     */
    private final MessageDispatchWakeupService messageDispatchWakeupService;
    /**
     * MQ 生产者路由器
     */
    private final MqProducerRouter mqProducerRouter;

    /**
     * 构造消息发布服务
     *
     * @param transactionalMessageRepository 事务消息仓储
     * @param messagePayloadSerializer       消息负载序列化器
     * @param messageDispatchWakeupService   派发线程唤醒器
     * @param mqProducerRouter               MQ 生产者路由器
     */
    public MessagePublishService(TransactionalMessageRepository transactionalMessageRepository,
                                 MessagePayloadSerializer messagePayloadSerializer,
                                 MessageDispatchWakeupService messageDispatchWakeupService,
                                 MqProducerRouter mqProducerRouter) {
        this.transactionalMessageRepository = transactionalMessageRepository;
        this.messagePayloadSerializer = messagePayloadSerializer;
        this.messageDispatchWakeupService = messageDispatchWakeupService;
        this.mqProducerRouter = mqProducerRouter;
    }

    /**
     * 保存消息并返回消息 id
     *
     * @param mqType  MQ 类型
     * @param message 事务消息
     * @param <T>     负载类型
     * @return 消息 id
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public <T> String send(MqType mqType, TransactionalMessage<T> message) {
        return this.doSave(mqType, message, null, null);
    }

    /**
     * 保存延迟发送消息并返回消息 id
     *
     * @param mqType  MQ 类型
     * @param message 事务消息
     * @param delay   延迟时长
     * @param <T>     负载类型
     * @return 消息 id
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public <T> String sendAfter(MqType mqType, TransactionalMessage<T> message, Duration delay) {
        return this.doSave(mqType, message, null, this.calculateNextDispatchTime(delay));
    }

    /**
     * 保存带父消息上下文的消息并返回消息 id
     *
     * @param mqType       MQ 类型
     * @param message      事务消息
     * @param parentContext 父消息上下文
     * @param <T>           负载类型
     * @return 消息 id
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public <T> String sendWithParent(MqType mqType, TransactionalMessage<T> message, ConsumeContext parentContext) {
        return this.doSave(mqType, message, parentContext, null);
    }

    /**
     * 保存带父消息上下文的延迟消息并返回消息 id
     *
     * @param mqType        MQ 类型
     * @param message       新的事务消息
     * @param parentContext 父消息上下文
     * @param delay         延迟时长
     * @param <T>           负载类型
     * @return 新消息 id
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public <T> String sendWithParentAfter(MqType mqType, TransactionalMessage<T> message,
                                         ConsumeContext parentContext, Duration delay) {
        return this.doSave(mqType, message, parentContext, this.calculateNextDispatchTime(delay));
    }

    /**
     * 回放指定时间段内已发送成功的消息
     *
     * @param mqType    MQ 类型
     * @param startTime 回放起始时间（包含）
     * @param endTime   回放结束时间（包含）
     * @return 本次重置为待派发状态的消息条数
     */
    @Override
    @Transactional(rollbackFor = Exception.class, propagation = Propagation.MANDATORY)
    public long replay(MqType mqType, Date startTime, Date endTime) {
        return this.replay(new MessageReplayRequest()
                .setMqType(mqType)
                .setStartTime(startTime)
                .setEndTime(endTime));
    }

    /**
     * 按过滤条件分批回放指定时间段内已发送成功的消息
     *
     * <p>该方法必须在调用方已有事务内执行：先按复合游标分批重置主表消息，
     * 再按需分批将历史表已发送成功消息回迁到主表；回放保留各消息原有的发送成功时间
     * （{@code update_time}）及投递顺序值，使后台派发线程按原发送时序投递。
     * 当总回放条数大于 0 时，注册事务提交后钩子唤醒本地后台派发线程</p>
     *
     * <p>注意：在 MySQL InnoDB 默认 {@code REPEATABLE READ} 隔离级别下，若回放与定时归档并发执行，
     * 阶段一固定 MVCC 快照后阶段二可能错过归档任务随后提交到历史表的记录；并发窗口下建议使用
     * {@code READ COMMITTED} 或避开归档时段</p>
     *
     * @param request 回放请求参数
     * @return 本次重置为待派发状态的消息条数
     */
    @Override
    @Transactional(rollbackFor = Exception.class, propagation = Propagation.MANDATORY)
    public long replay(MessageReplayRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("replay request must not be null");
        }
        this.validateMqType(request.getMqType());
        Date startTime = request.getStartTime();
        Date endTime = request.getEndTime();
        if (startTime == null || endTime == null) {
            throw new IllegalArgumentException("startTime and endTime must not be null");
        }
        if (startTime.after(endTime)) {
            throw new IllegalArgumentException("startTime must not be after endTime");
        }
        Date replayStartedAt = new Date();
        if (startTime.after(replayStartedAt)) {
            return 0L;
        }
        Date effectiveEndTime = endTime.after(replayStartedAt) ? replayStartedAt : endTime;
        MessageReplayRequest normalizedRequest = new MessageReplayRequest()
                .setMqType(request.getMqType())
                .setStartTime(startTime)
                .setEndTime(effectiveEndTime)
                .setDestination(this.normalizeOptionalFilter(request.getDestination()))
                .setRoute(request.getMqType() == MqType.KAFKA
                        ? request.getRoute() : this.normalizeOptionalFilter(request.getRoute()))
                .setProducerCode(this.normalizeOptionalFilter(request.getProducerCode()))
                .setIncludeHistory(request.isIncludeHistory());
        long activeReplayed = this.replayActiveMessages(normalizedRequest, replayStartedAt);
        long historyReplayed = normalizedRequest.isIncludeHistory()
                ? this.replayHistoryMessages(normalizedRequest, replayStartedAt)
                : 0L;
        long totalReplayed = activeReplayed + historyReplayed;
        if (totalReplayed > 0L) {
            this.notifyDispatchAfterCommit();
        }
        return totalReplayed;
    }

    /**
     * 在独立事务中保存下一轮消费重试消息
     *
     * @param mqType         MQ 类型
     * @param message        待重试消息
     * @param consumeContext 当前消费上下文
     * @param delay          下一轮重试间隔
     * @param failureMessage 本次失败信息
     * @param <T>            负载类型
     * @return 是否首次创建该轮重试；返回 false 表示该轮重试已经存在
     */
    @Transactional(rollbackFor = Exception.class, propagation = Propagation.REQUIRES_NEW)
    public <T> boolean scheduleConsumeRetry(MqType mqType, TransactionalMessage<T> message,
                                            ConsumeContext consumeContext, Duration delay,
                                            String failureMessage) {
        this.validateDelay(delay);
        TransactionalMessageRecord record = this.buildConsumeRetryRecord(mqType, message, consumeContext,
                failureMessage);
        record.setMessageStatus(MessageStatus.INIT);
        record.setNextDispatchTime(this.calculateNextDispatchTime(delay));
        boolean saved = this.saveConsumeRetryIfAbsent(record);
        if (saved) {
            this.notifyDispatchAfterCommit();
        }
        return saved;
    }

    /**
     * 在独立事务中将消费者停止重试的失败记录直接保存到历史表
     *
     * @param mqType         MQ 类型
     * @param message        消费失败消息
     * @param consumeContext 当前消费上下文
     * @param failureMessage 本次失败信息
     * @param <T>            负载类型
     */
    @Transactional(rollbackFor = Exception.class, propagation = Propagation.REQUIRES_NEW)
    public <T> void recordConsumeRetryStopped(MqType mqType, TransactionalMessage<T> message,
                                              ConsumeContext consumeContext, String failureMessage) {
        TransactionalMessageRecord record = this.buildConsumeRetryRecord(mqType, message, consumeContext,
                failureMessage);
        record.setMessageStatus(MessageStatus.DEAD);
        record.setNextDispatchTime(null);
        this.saveDeadConsumeRetryIfAbsent(record);
    }

    /**
     * 保存消息记录
     *
     * @param mqType            MQ 类型
     * @param message           事务消息
     * @param parentContext     父消息上下文
     * @param nextDispatchTime 最早派发时间；为 {@code null} 时保留记录的默认立即派发时间
     * @param <T>               负载类型
     * @return 保存后的消息 id
     */
    private <T> String doSave(MqType mqType, TransactionalMessage<T> message, ConsumeContext parentContext,
                              Date nextDispatchTime) {
        this.validateMqType(mqType);
        String payloadText = this.messagePayloadSerializer.serialize(message.getPayload());
        TransactionalMessageRecord record = parentContext == null
                ? TransactionalMessageRecord.from(mqType, message, payloadText)
                : TransactionalMessageRecord.from(mqType, message, payloadText, parentContext);
        if (nextDispatchTime != null) {
            record.setNextDispatchTime(nextDispatchTime);
        }
        this.ensureIds(record);
        TransactionalMessageRecord saved = this.transactionalMessageRepository.save(record);
        this.notifyDispatchAfterCommit();
        return saved.getId();
    }

    /**
     * 校验 MQ 类型及其生产者适配器
     *
     * @param mqType MQ 类型
     */
    private void validateMqType(MqType mqType) {
        if (mqType == null) {
            throw new IllegalArgumentException("mqType must not be null");
        }
        if (this.mqProducerRouter == null || !this.mqProducerRouter.supports(mqType)) {
            throw new IllegalArgumentException("unsupported mqType: " + mqType);
        }
    }

    /**
     * 补充消息记录所需的标识字段
     *
     * @param record 消息记录
     */
    private void ensureIds(TransactionalMessageRecord record) {
        if (record.getId() == null || record.getId().trim().isEmpty()) {
            record.setId(ObjectIdGenerator.generate());
        }
        if (record.getOriginalMessageId() == null || record.getOriginalMessageId().trim().isEmpty()) {
            record.setOriginalMessageId(record.getId());
        }
        if (record.getRetryCount() == null) {
            record.setRetryCount(0);
        }
        if (record.getRootId() == null || record.getRootId().trim().isEmpty()) {
            record.setRootId(record.getId());
        }
    }

    /**
     * 构建下一轮消费重试记录
     *
     * @param mqType         MQ 类型
     * @param message        消息
     * @param consumeContext 当前消费上下文
     * @param failureMessage 本次失败信息
     * @param <T>            负载类型
     * @return 下一轮消费重试记录
     */
    private <T> TransactionalMessageRecord buildConsumeRetryRecord(MqType mqType, TransactionalMessage<T> message,
                                                                   ConsumeContext consumeContext,
                                                                   String failureMessage) {
        this.validateMqType(mqType);
        if (message == null) {
            throw new IllegalArgumentException("message must not be null");
        }
        if (consumeContext == null || consumeContext.getId() == null
                || consumeContext.getId().trim().isEmpty()) {
            throw new IllegalArgumentException("consumeContext message id must not be blank");
        }
        if (consumeContext.getRetryCount() < 0) {
            throw new IllegalArgumentException("retryCount must not be negative");
        }
        String payloadText = this.messagePayloadSerializer.serialize(message.getPayload());
        TransactionalMessageRecord record = TransactionalMessageRecord.from(mqType, message, payloadText);
        this.ensureIds(record);
        record.setOriginalMessageId(this.resolveOriginalMessageId(consumeContext));
        record.setRetryCount(Math.addExact(consumeContext.getRetryCount(), 1));
        record.setConsumerCode(consumeContext.getConsumerCode());
        record.setParentId(consumeContext.getParentId());
        record.setRootId(consumeContext.getRootId());
        record.setLastError(this.truncateError(failureMessage));
        return record;
    }

    /**
     * 解析原始消息 id
     *
     * @param consumeContext 消费上下文
     * @return 原始消息 id
     */
    private String resolveOriginalMessageId(ConsumeContext consumeContext) {
        if (consumeContext.getOriginalMessageId() == null
                || consumeContext.getOriginalMessageId().trim().isEmpty()) {
            return consumeContext.getId();
        }
        return consumeContext.getOriginalMessageId();
    }

    /**
     * 校验重试间隔
     *
     * @param delay 重试间隔
     */
    private void validateDelay(Duration delay) {
        if (delay == null || delay.isZero() || delay.isNegative()) {
            throw new IllegalArgumentException("delay must be greater than zero");
        }
    }

    /**
     * 计算消息最早派发时间
     *
     * @param delay 延迟时长
     * @return 最早派发时间
     */
    private Date calculateNextDispatchTime(Duration delay) {
        this.validateDelay(delay);
        long delayMillis;
        try {
            delayMillis = delay.toMillis();
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("delay is too large", ex);
        }
        if (delayMillis < 1L) {
            throw new IllegalArgumentException("delay must be at least 1 millisecond");
        }
        try {
            return new Date(Math.addExact(System.currentTimeMillis(), delayMillis));
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("delay is too large", ex);
        }
    }

    /**
     * 截断失败信息
     *
     * @param failureMessage 失败信息
     * @return 可持久化的失败信息
     */
    private String truncateError(String failureMessage) {
        if (failureMessage == null || failureMessage.length() <= MAX_ERROR_LENGTH) {
            return failureMessage;
        }
        return failureMessage.substring(0, MAX_ERROR_LENGTH);
    }

    /**
     * 按复合游标分批重置主表中的已发送成功消息
     *
     * @param normalizedRequest    规范化后的回放请求参数
     * @param fallbackDispatchTime 缺失原更新时间时的兜底派发时间
     * @return 主表本次重置成功的消息条数
     */
    private long replayActiveMessages(MessageReplayRequest normalizedRequest, Date fallbackDispatchTime) {
        long totalReplayed = 0L;
        Date afterUpdateTime = null;
        String afterId = null;
        while (true) {
            List<TransactionalMessageRecord> candidates = this.transactionalMessageRepository.findReplayCandidates(
                    normalizedRequest, afterUpdateTime, afterId, REPLAY_BATCH_SIZE);
            if (candidates == null || candidates.isEmpty()) {
                break;
            }
            List<TransactionalMessageRecord> validCandidates = new ArrayList<>(candidates.size());
            for (TransactionalMessageRecord candidate : candidates) {
                if (this.matchesReplayCandidate(normalizedRequest, candidate)) {
                    validCandidates.add(candidate);
                }
            }
            if (!validCandidates.isEmpty()) {
                List<String> candidateIds = new ArrayList<>(validCandidates.size());
                for (TransactionalMessageRecord candidate : validCandidates) {
                    candidateIds.add(candidate.getId());
                }
                int replayed = this.transactionalMessageRepository.resetMessagesForReplay(candidateIds,
                        fallbackDispatchTime);
                if (replayed > 0) {
                    totalReplayed += replayed;
                }
            }
            if (candidates.size() < REPLAY_BATCH_SIZE) {
                break;
            }
            TransactionalMessageRecord lastCandidate = candidates.get(candidates.size() - 1);
            if (lastCandidate == null || lastCandidate.getId() == null || lastCandidate.getUpdateTime() == null) {
                break;
            }
            if (lastCandidate.getUpdateTime().equals(afterUpdateTime) && lastCandidate.getId().equals(afterId)) {
                break;
            }
            afterUpdateTime = lastCandidate.getUpdateTime();
            afterId = lastCandidate.getId();
        }
        return totalReplayed;
    }

    /**
     * 按复合游标分批将历史表中的已发送成功消息回迁到主表
     *
     * @param normalizedRequest    规范化后的回放请求参数
     * @param fallbackDispatchTime 原更新时间为空时的兜底派发时间
     * @return 历史表本次回迁成功的消息条数
     */
    private long replayHistoryMessages(MessageReplayRequest normalizedRequest, Date fallbackDispatchTime) {
        long totalReplayed = 0L;
        Date afterUpdateTime = null;
        String afterId = null;
        while (true) {
            List<TransactionalMessageRecord> candidates = this.transactionalMessageRepository
                    .findHistoryReplayCandidates(normalizedRequest, afterUpdateTime, afterId,
                            HISTORY_REPLAY_BATCH_SIZE);
            if (candidates == null || candidates.isEmpty()) {
                break;
            }
            List<TransactionalMessageRecord> validCandidates = new ArrayList<>(candidates.size());
            for (TransactionalMessageRecord candidate : candidates) {
                if (this.matchesReplayCandidate(normalizedRequest, candidate)) {
                    validCandidates.add(candidate);
                }
            }
            if (!validCandidates.isEmpty()) {
                totalReplayed += this.restoreHistoryBatch(validCandidates, fallbackDispatchTime);
            }
            if (candidates.size() < HISTORY_REPLAY_BATCH_SIZE) {
                break;
            }
            TransactionalMessageRecord lastCandidate = candidates.get(candidates.size() - 1);
            if (lastCandidate == null || lastCandidate.getId() == null || lastCandidate.getUpdateTime() == null) {
                break;
            }
            if (lastCandidate.getUpdateTime().equals(afterUpdateTime) && lastCandidate.getId().equals(afterId)) {
                break;
            }
            afterUpdateTime = lastCandidate.getUpdateTime();
            afterId = lastCandidate.getId();
        }
        return totalReplayed;
    }

    /**
     * 校验候选身份、Kafka topic 和原始键，避免数据库排序规则匹配到额外的候选。
     *
     * @param request   回放请求
     * @param candidate 回放候选消息
     * @return 是否可以回放该候选消息
     */
    private boolean matchesReplayCandidate(MessageReplayRequest request, TransactionalMessageRecord candidate) {
        if (candidate == null || candidate.getId() == null || candidate.getId().trim().isEmpty()) {
            return false;
        }
        if (request.getMqType() != MqType.KAFKA) {
            return true;
        }
        return (request.getDestination() == null
                || request.getDestination().equals(this.normalizeOptionalFilter(candidate.getDestination())))
                && (request.getRoute() == null || request.getRoute().equals(candidate.getRoute()));
    }

    /**
     * 优先整批回迁历史消息，遇到并发部分抢占或唯一键冲突时回退到逐条处理
     *
     * @param candidates           本批待回迁的历史消息候选记录
     * @param fallbackDispatchTime 原更新时间为空时的兜底派发时间
     * @return 实际回迁成功的消息条数
     */
    private long restoreHistoryBatch(List<TransactionalMessageRecord> candidates, Date fallbackDispatchTime) {
        try {
            return this.transactionalMessageRepository.restoreHistoryMessagesForReplayBatch(candidates,
                    fallbackDispatchTime);
        } catch (HistoryReplayBatchFallbackException ex) {
            log.warn("Fallback to single-record history replay due to partial concurrent claim, batchSize={}",
                    candidates.size(), ex);
            return this.restoreHistorySingleBySingle(candidates, fallbackDispatchTime);
        } catch (DataIntegrityViolationException ex) {
            if (!DuplicateKeyDetector.isDuplicate(ex)) {
                throw ex;
            }
            log.warn("Fallback to single-record history replay due to duplicate key in batch, batchSize={}",
                    candidates.size(), ex);
            return this.restoreHistorySingleBySingle(candidates, fallbackDispatchTime);
        }
    }

    /**
     * 按主键升序逐条回迁历史消息，跳过唯一键冲突记录并透传非唯一键异常
     *
     * @param candidates           本批待回迁的历史消息候选记录
     * @param fallbackDispatchTime 原更新时间为空时的兜底派发时间
     * @return 逐条回迁成功的消息条数
     */
    private long restoreHistorySingleBySingle(List<TransactionalMessageRecord> candidates, Date fallbackDispatchTime) {
        List<TransactionalMessageRecord> orderedCandidates = new ArrayList<>(candidates);
        orderedCandidates.sort(Comparator.comparing(TransactionalMessageRecord::getId));
        long replayed = 0L;
        for (TransactionalMessageRecord candidate : orderedCandidates) {
            try {
                replayed += this.transactionalMessageRepository.restoreHistoryMessageForReplay(candidate,
                        fallbackDispatchTime);
            } catch (DataIntegrityViolationException ex) {
                if (!DuplicateKeyDetector.isDuplicate(ex)) {
                    throw ex;
                }
                log.warn("Skip duplicate history message during single replay, id={}, originalMessageId={}, retryCount={}",
                        candidate.getId(), candidate.getOriginalMessageId(), candidate.getRetryCount(), ex);
            }
        }
        return replayed;
    }

    /**
     * 保存消费重试记录，并将唯一键冲突视为记录已存在。
     *
     * <p>仓储实现应让唯一键异常跨越独立事务边界后再由本方法捕获，避免部分数据库在语句失败后
     * 将当前事务保持为不可提交状态。</p>
     *
     * @param record 消费重试记录
     * @return 是否首次创建记录
     */
    private boolean saveConsumeRetryIfAbsent(TransactionalMessageRecord record) {
        try {
            this.transactionalMessageRepository.saveConsumeRetry(record);
            return true;
        } catch (DataIntegrityViolationException ex) {
            if (DuplicateKeyDetector.isDuplicate(ex)) {
                return false;
            }
            throw ex;
        }
    }

    /**
     * 保存死信历史记录，并将唯一键冲突视为该死信已经可靠归档。
     *
     * @param record 死信记录
     */
    private void saveDeadConsumeRetryIfAbsent(TransactionalMessageRecord record) {
        try {
            this.transactionalMessageRepository.saveDeadConsumeRetry(record);
        } catch (DataIntegrityViolationException ex) {
            if (!DuplicateKeyDetector.isDuplicate(ex)) {
                throw ex;
            }
            // ACK 或 offset 提交失败可能导致原消息再次到达，历史表唯一键可证明死信已经归档
        }
    }

    /**
     * 规范化可选文本过滤条件，空白文本按未指定处理
     *
     * @param value 原始过滤文本
     * @return 去首尾空白后的文本；为空或空白时返回 {@code null}
     */
    private String normalizeOptionalFilter(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 在事务提交后唤醒派发线程
     */
    private void notifyDispatchAfterCommit() {
        if (this.messageDispatchWakeupService == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    MessagePublishService.this.messageDispatchWakeupService.wakeup();
                }
            });
            return;
        }
        this.messageDispatchWakeupService.wakeup();
    }
}
