package org.rdlinux.transactionalmq.core.service;

import lombok.extern.slf4j.Slf4j;
import org.rdlinux.transactionalmq.common.entity.BaseEntity;
import org.rdlinux.transactionalmq.common.enums.SendStatus;
import org.rdlinux.transactionalmq.common.id.ObjectIdGenerator;
import org.rdlinux.transactionalmq.core.model.DispatchMessage;
import org.rdlinux.transactionalmq.core.model.MessageSendLogRecord;
import org.rdlinux.transactionalmq.core.model.TransactionalMessageRecord;
import org.rdlinux.transactionalmq.core.mq.MqProducerRouter;
import org.rdlinux.transactionalmq.core.repository.MessageSendLogRepository;
import org.rdlinux.transactionalmq.core.repository.TransactionalMessageRepository;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 事务消息派发服务骨架
 */
@Slf4j
public class MessageDispatchService {

    /**
     * 发送描述最大长度
     */
    private static final int MAX_DESCRIPTION_LENGTH = 512;
    /**
     * 每个毫秒为同一派发实例预留的顺序值数量
     */
    private static final long SEND_ORDER_UNITS_PER_MILLISECOND = 1000L;

    /**
     * 当前派发实例生成的最近一次投递顺序值
     */
    private final AtomicLong lastSendSequence = new AtomicLong();

    /**
     * 事务消息仓储
     */
    private final TransactionalMessageRepository transactionalMessageRepository;
    /**
     * MQ 生产者路由器
     */
    private final MqProducerRouter mqProducerRouter;
    /**
     * 发送日志仓储
     */
    private final MessageSendLogRepository messageSendLogRepository;

    /**
     * 构造消息派发服务
     *
     * @param transactionalMessageRepository 事务消息仓储
     * @param mqProducerRouter               MQ 路由器
     */
    public MessageDispatchService(TransactionalMessageRepository transactionalMessageRepository,
                                  MqProducerRouter mqProducerRouter) {
        this(transactionalMessageRepository, mqProducerRouter, null);
    }

    /**
     * 构造消息派发服务
     *
     * @param transactionalMessageRepository 事务消息仓储
     * @param mqProducerRouter               MQ 路由器
     * @param messageSendLogRepository       发送日志仓储
     */
    public MessageDispatchService(TransactionalMessageRepository transactionalMessageRepository,
                                  MqProducerRouter mqProducerRouter, MessageSendLogRepository messageSendLogRepository) {
        this.transactionalMessageRepository = transactionalMessageRepository;
        this.mqProducerRouter = mqProducerRouter;
        this.messageSendLogRepository = messageSendLogRepository;
    }

    /**
     * 领取待派发消息并交给 MQ 适配器
     *
     * <p>按仓储返回的 {@code next_dispatch_time ASC, send_order ASC, id ASC} 顺序逐条抢占并投递 MQ。
     * 适配器返回成功时记录发送时间与顺序值，
     * 在批量回写派发结果前按主键升序排列结果集以避免多行状态更新死锁</p>
     *
     * @param limit 领取条数
     * @return 本次派发数量
     */
    public int dispatchPendingMessages(int limit) {
        List<TransactionalMessageRecord> candidates = this.transactionalMessageRepository.findDispatchCandidates(limit);
        List<TransactionalMessageRecord> successRecords = new ArrayList<>();
        List<TransactionalMessageRecord> failedRecords = new ArrayList<>();
        for (TransactionalMessageRecord candidate : candidates) {
            TransactionalMessageRecord record = this.transactionalMessageRepository.claimDispatchMessage(candidate);
            if (record == null) {
                continue;
            }
            try {
                this.mqProducerRouter.send(DispatchMessage.from(record));
            } catch (RuntimeException ex) {
                this.saveSendLog(record, SendStatus.FAILED, ex.getMessage());
                failedRecords.add(record);
                continue;
            }
            long sentAt = System.currentTimeMillis();
            record.setUpdateTime(new Date(sentAt));
            long sendSequence = this.lastSendSequence.updateAndGet(
                    previous -> Math.max(previous + 1L, sentAt * SEND_ORDER_UNITS_PER_MILLISECOND));
            record.setSendOrder(String.format(Locale.ROOT, "%019d-%s", sendSequence, ObjectIdGenerator.generate()));
            this.saveSendLog(record, SendStatus.SUCCESS, "send success");
            successRecords.add(record);
        }
        Comparator<TransactionalMessageRecord> idComparator = Comparator.comparing(
                BaseEntity::getId, Comparator.nullsLast(String::compareTo));
        successRecords.sort(idComparator);
        failedRecords.sort(idComparator);
        this.transactionalMessageRepository.markDispatchSuccess(successRecords);
        this.transactionalMessageRepository.markDispatchFailed(failedRecords);
        return successRecords.size() + failedRecords.size();
    }

    /**
     * 查询最近一条待派发消息的未来派发时间
     *
     * @return 最近的未来派发时间；没有未来待派发消息时返回 {@code null}
     */
    public Date findNextDispatchTime() {
        return this.transactionalMessageRepository.findNextDispatchTime();
    }

    /**
     * 保存消息发送日志
     *
     * @param record 消息记录
     * @param sendStatus 发送状态
     * @param description 发送描述
     */
    private void saveSendLog(TransactionalMessageRecord record, SendStatus sendStatus, String description) {
        if (this.messageSendLogRepository == null) {
            return;
        }
        MessageSendLogRecord logRecord = new MessageSendLogRecord();
        logRecord.setId(record.getId());
        logRecord.setMessageKey(record.getMessageKey());
        logRecord.setProducerCode(record.getProducerCode());
        logRecord.setMqType(record.getMqType());
        logRecord.setParentId(record.getParentId());
        logRecord.setRootId(record.getRootId());
        logRecord.setSendStatus(sendStatus);
        logRecord.setRetryCount(record.getRetryCount() == null ? 0 : record.getRetryCount());
        logRecord.setLastSendTime(new Date());
        logRecord.setDescription(this.truncateDescription(description));
        try {
            this.messageSendLogRepository.save(logRecord);
        } catch (DataIntegrityViolationException ex) {
            if (!DuplicateKeyDetector.isDuplicate(ex)) {
                throw ex;
            }
            log.debug("Ignore duplicate message send log, messageId={}", record.getId());
        }
    }

    /**
     * 截断发送描述
     *
     * @param description 原始发送描述
     * @return 截断后的发送描述
     */
    private String truncateDescription(String description) {
        if (description == null || description.length() <= MAX_DESCRIPTION_LENGTH) {
            return description;
        }
        return description.substring(0, MAX_DESCRIPTION_LENGTH);
    }
}
