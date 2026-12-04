package org.rdlinux.transactionalmq.store.ezmybatis.repository;

import org.rdlinux.ezmybatis.core.EzDelete;
import org.rdlinux.ezmybatis.core.EzQuery;
import org.rdlinux.ezmybatis.core.EzUpdate;
import org.rdlinux.ezmybatis.core.dao.EzDao;
import org.rdlinux.ezmybatis.core.sqlstruct.EntityField;
import org.rdlinux.ezmybatis.core.sqlstruct.ObjArg;
import org.rdlinux.ezmybatis.core.sqlstruct.Select;
import org.rdlinux.ezmybatis.core.sqlstruct.condition.Condition;
import org.rdlinux.ezmybatis.core.sqlstruct.table.EntityTable;
import org.rdlinux.ezmybatis.enumeration.AndOr;
import org.rdlinux.transactionalmq.api.model.MessageReplayRequest;
import org.rdlinux.transactionalmq.common.entity.BaseEntity;
import org.rdlinux.transactionalmq.common.enums.MessageStatus;
import org.rdlinux.transactionalmq.common.enums.MqType;
import org.rdlinux.transactionalmq.common.id.ObjectIdGenerator;
import org.rdlinux.transactionalmq.core.model.TransactionalMessageRecord;
import org.rdlinux.transactionalmq.core.repository.HistoryReplayBatchFallbackException;
import org.rdlinux.transactionalmq.core.repository.TransactionalMessageRepository;
import org.rdlinux.transactionalmq.core.service.DuplicateKeyDetector;
import org.rdlinux.transactionalmq.core.service.TxnMqTransactionalService;
import org.rdlinux.transactionalmq.store.ezmybatis.entity.TransactionalMessageEntity;
import org.rdlinux.transactionalmq.store.ezmybatis.entity.TransactionalMessageHistoryEntity;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.util.*;

/**
 * 基于 ez-mybatis 的事务消息仓储实现
 */
@Repository
public class EzMybatisTransactionalMessageRepository implements TransactionalMessageRepository {

    /**
     * 派发锁持有时间（毫秒）
     */
    private static final long DISPATCH_LOCK_MILLIS = 5 * 60 * 1000L;
    /**
     * 派发失败后的重试间隔（毫秒）
     */
    private static final long RETRY_DELAY_MILLIS = 60 * 1000L;
    /**
     * 单次回放重置或历史回迁删除 SQL 中 IN 子句最大主键数
     */
    private static final int MAX_REPLAY_UPDATE_BATCH_SIZE = 500;
    /**
     * 历史回放批量写入单次分片条数（50 行低于 SQL Server 参数上限，并控制 Oracle INSERT ALL 语句体积）
     */
    private static final int MAX_HISTORY_BATCH_INSERT_SIZE = 50;
    /**
     * 事务消息实体表
     */
    private static final EntityTable TABLE = EntityTable.of(TransactionalMessageEntity.class);
    /**
     * 事务消息历史实体表
     */
    private static final EntityTable HISTORY_TABLE = EntityTable.of(TransactionalMessageHistoryEntity.class);

    static {
        HISTORY_TABLE.setAlias("tmh");
    }

    /**
     * 当前实例的派发所有者标识
     */
    private static final String DISPATCH_OWNER = ObjectIdGenerator.generate();

    /**
     * ez-mybatis 数据访问对象
     */
    @Resource
    private EzDao ezDao;

    /**
     * 可选事务边界辅助服务，用于在归档写入历史表时开启嵌套保存点事务隔离唯一键冲突
     */
    @Autowired(required = false)
    private TxnMqTransactionalService txnMqTransactionalService;

    /**
     * 保存事务消息记录
     *
     * @param record 事务消息记录
     * @return 保存后的事务消息记录
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public TransactionalMessageRecord save(TransactionalMessageRecord record) {
        TransactionalMessageEntity entity = TransactionalMessageEntityMapper.toEntity(record);
        this.ezDao.insert(entity);
        this.applyGeneratedIdentity(record, entity);
        return TransactionalMessageEntityMapper.toRecord(entity);
    }

    /**
     * 保存消费重试消息记录
     *
     * @param record 消费重试消息记录
     */
    @Override
    @Transactional(rollbackFor = Exception.class, propagation = Propagation.REQUIRES_NEW)
    public void saveConsumeRetry(TransactionalMessageRecord record) {
        TransactionalMessageEntity entity = TransactionalMessageEntityMapper.toEntity(record);
        this.ezDao.insert(entity);
        this.applyGeneratedIdentity(record, entity);
    }

    /**
     * 将停止重试的死信记录直接写入事务消息历史表
     *
     * @param record 死信记录
     */
    @Override
    @Transactional(rollbackFor = Exception.class, propagation = Propagation.REQUIRES_NEW)
    public void saveDeadConsumeRetry(TransactionalMessageRecord record) {
        TransactionalMessageHistoryEntity entity = TransactionalMessageEntityMapper.toHistoryEntity(record);
        this.ezDao.insert(entity);
        this.applyGeneratedIdentity(record, entity);
    }

    /**
     * 按计划时间、原投递顺序值及主键查询待派发的事务消息
     *
     * @param limit 最大查询条数
     * @return 待派发事务消息
     */
    @Override
    public List<TransactionalMessageRecord> findDispatchCandidates(int limit) {
        if (limit < 1) {
            return Collections.emptyList();
        }
        Date now = new Date();
        EzQuery<TransactionalMessageEntity> query = EzQuery.builder(TransactionalMessageEntity.class)
                .from(TABLE)
                .select(Select.EzSelectBuilder::addAll)
                .where(w -> w
                        .add(TABLE.field(TransactionalMessageEntity.Fields.messageStatus).in(MessageStatus.INIT,
                                MessageStatus.RETRYING, MessageStatus.SENDING))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.nextDispatchTime).le(now)))
                .orderBy(o -> o
                        .add(TABLE.field(TransactionalMessageEntity.Fields.nextDispatchTime))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.sendOrder))
                        .add(TABLE.field(BaseEntity.Fields.id)))
                .page(1, limit)
                .build();
        List<TransactionalMessageEntity> entities = this.ezDao.query(query);
        List<TransactionalMessageRecord> records = new ArrayList<>(entities.size());
        for (TransactionalMessageEntity entity : entities) {
            records.add(TransactionalMessageEntityMapper.toRecord(entity));
        }
        return records;
    }

    /**
     * 查询最近一条待派发消息的未来派发时间
     *
     * @return 最近的未来派发时间；没有未来待派发消息时返回 {@code null}
     */
    @Override
    public Date findNextDispatchTime() {
        Date now = new Date();
        EzQuery<Date> query = EzQuery.builder(Date.class)
                .from(TABLE)
                .select(s -> s.add(TABLE.field(TransactionalMessageEntity.Fields.nextDispatchTime)))
                .where(w -> w
                        .add(TABLE.field(TransactionalMessageEntity.Fields.messageStatus).in(MessageStatus.INIT,
                                MessageStatus.RETRYING, MessageStatus.SENDING))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.nextDispatchTime).gt(now)))
                .orderBy(o -> o
                        .add(TABLE.field(TransactionalMessageEntity.Fields.nextDispatchTime))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.sendOrder))
                        .add(TABLE.field(BaseEntity.Fields.id)))
                .page(1, 1)
                .build();
        return this.ezDao.queryOne(query);
    }

    /**
     * 领取一条待派发消息并设置派发锁
     *
     * @param record 待领取消息
     * @return 领取成功后的消息，领取失败时返回 null
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public TransactionalMessageRecord claimDispatchMessage(TransactionalMessageRecord record) {
        Date now = new Date();
        TransactionalMessageEntity entity = TransactionalMessageEntityMapper.toEntity(record);
        entity.setMessageStatus(MessageStatus.SENDING);
        entity.setUpdateTime(now);
        entity.setNextDispatchTime(new Date(now.getTime() + DISPATCH_LOCK_MILLIS));
        entity.setDispatchOwner(DISPATCH_OWNER);
        entity.setDispatchToken(ObjectIdGenerator.generate());
        entity.setDispatchExpireTime(entity.getNextDispatchTime());
        entity.setSendOrder(null);
        int updated = this.ezDao.ezUpdate(EzUpdate.update(TABLE)
                .set(s -> s
                        .add(TABLE.field(TransactionalMessageEntity.Fields.messageStatus).set(entity.getMessageStatus()))
                        .add(TABLE.field(BaseEntity.Fields.updateTime).set(entity.getUpdateTime()))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.nextDispatchTime).set(entity.getNextDispatchTime()))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.dispatchOwner).set(entity.getDispatchOwner()))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.dispatchToken).set(entity.getDispatchToken()))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.dispatchExpireTime)
                                .set(entity.getDispatchExpireTime())))
                .where(w -> w
                        .add(TABLE.field(BaseEntity.Fields.id).eq(entity.getId()))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.messageStatus).in(MessageStatus.INIT,
                                MessageStatus.RETRYING, MessageStatus.SENDING))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.nextDispatchTime).le(now)))
                .build());
        return updated > 0 ? TransactionalMessageEntityMapper.toRecord(entity) : null;
    }

    /**
     * 标记消息派发成功
     *
     * <p>内部按主键升序更新，保证多行状态回写的并发加锁顺序一致</p>
     *
     * @param records 已成功派发的消息
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void markDispatchSuccess(List<TransactionalMessageRecord> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        for (TransactionalMessageRecord record : this.sortByIdAscending(records)) {
            this.markDispatchResult(record, MessageStatus.SUCCESS, null);
        }
    }

    /**
     * 标记消息派发失败并安排重试
     *
     * <p>内部按主键升序更新，保证多行状态回写的并发加锁顺序一致</p>
     *
     * @param records 派发失败的消息
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void markDispatchFailed(List<TransactionalMessageRecord> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        Date nextDispatchTime = new Date(System.currentTimeMillis() + RETRY_DELAY_MILLIS);
        for (TransactionalMessageRecord record : this.sortByIdAscending(records)) {
            this.markDispatchResult(record, MessageStatus.RETRYING, nextDispatchTime);
        }
    }

    /**
     * 按主键升序复制消息记录列表
     *
     * @param records 原始消息记录列表
     * @return 按主键升序排列的新列表
     */
    private List<TransactionalMessageRecord> sortByIdAscending(List<TransactionalMessageRecord> records) {
        List<TransactionalMessageRecord> orderedRecords = new ArrayList<>(records);
        orderedRecords.sort(Comparator.comparing(BaseEntity::getId, Comparator.nullsLast(String::compareTo)));
        return orderedRecords;
    }

    /**
     * 更新消息派发结果，成功时间与顺序值使用适配器返回后采集的值
     *
     * @param record 消息记录
     * @param messageStatus 消息状态
     * @param nextDispatchTime 下一次派发时间
     */
    private void markDispatchResult(TransactionalMessageRecord record, MessageStatus messageStatus,
                                    Date nextDispatchTime) {
        String sendOrder = messageStatus == MessageStatus.SUCCESS ? record.getSendOrder() : null;
        Date updateTime = sendOrder != null && record.getUpdateTime() != null ? record.getUpdateTime() : new Date();
        EzUpdate.EzUpdateBuilder builder = EzUpdate.update(TABLE)
                .set(s -> {
                    s.add(TABLE.field(TransactionalMessageEntity.Fields.messageStatus).set(messageStatus))
                            .add(TABLE.field(BaseEntity.Fields.updateTime).set(updateTime))
                            .add(TABLE.field(TransactionalMessageEntity.Fields.sendOrder)
                                    .set(TransactionalMessageEntityMapper.defaultSendOrder(sendOrder)))
                            .add(TABLE.field(TransactionalMessageEntity.Fields.dispatchOwner).setToNull())
                            .add(TABLE.field(TransactionalMessageEntity.Fields.dispatchToken).setToNull())
                            .add(TABLE.field(TransactionalMessageEntity.Fields.dispatchExpireTime).setToNull());
                    if (nextDispatchTime == null) {
                        s.add(TABLE.field(TransactionalMessageEntity.Fields.nextDispatchTime).setToNull());
                    } else {
                        s.add(TABLE.field(TransactionalMessageEntity.Fields.nextDispatchTime).set(nextDispatchTime));
                    }
                })
                .where(w -> w
                        .add(TABLE.field(BaseEntity.Fields.id).eq(record.getId()))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.messageStatus).eq(MessageStatus.SENDING))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.dispatchToken).eq(record.getDispatchToken())));
        this.ezDao.ezUpdate(builder.build());
    }

    /**
     * 查询待清理的成功消息
     *
     * @param cleanupBefore 清理截止时间
     * @param limit 最大查询条数
     * @return 待清理成功消息
     */
    @Override
    public List<TransactionalMessageRecord> findSuccessCleanupCandidates(Date cleanupBefore, int limit) {
        if (cleanupBefore == null || limit < 1) {
            return Collections.emptyList();
        }
        EzQuery<TransactionalMessageEntity> query = EzQuery.builder(TransactionalMessageEntity.class)
                .from(TABLE)
                .select(Select.EzSelectBuilder::addAll)
                .where(w -> w
                        .add(TABLE.field(TransactionalMessageEntity.Fields.messageStatus), MessageStatus.SUCCESS)
                        .add(TABLE.field(BaseEntity.Fields.updateTime).le(cleanupBefore)))
                .page(1, limit)
                .build();
        List<TransactionalMessageEntity> entities = this.ezDao.query(query);
        if (entities == null || entities.isEmpty()) {
            return Collections.emptyList();
        }
        List<TransactionalMessageRecord> records = new ArrayList<>(entities.size());
        for (TransactionalMessageEntity entity : entities) {
            records.add(TransactionalMessageEntityMapper.toRecord(entity));
        }
        return records;
    }

    /**
     * 归档并删除一条成功消息
     *
     * @param record 成功消息记录
     * @param cleanupBefore 清理截止时间
     * @return 删除记录数
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int archiveSuccessMessage(TransactionalMessageRecord record, Date cleanupBefore) {
        if (record == null || cleanupBefore == null) {
            return 0;
        }
        TransactionalMessageEntity entity = TransactionalMessageEntityMapper.toEntity(record);
        if (this.claimArchiveMessage(entity, cleanupBefore) < 1) {
            return 0;
        }
        entity.setMessageStatus(MessageStatus.SUCCESS);
        this.insertHistoryIfAbsent(TransactionalMessageEntityMapper.toRecord(entity));
        return this.deleteArchivedMessage(entity);
    }

    /**
     * 将成功消息标记为归档中
     *
     * @param entity 事务消息实体
     * @param cleanupBefore 清理截止时间
     * @return 更新记录数
     */
    private int claimArchiveMessage(TransactionalMessageEntity entity, Date cleanupBefore) {
        return this.ezDao.ezUpdate(EzUpdate.update(TABLE)
                .set(s -> s
                        .add(TABLE.field(TransactionalMessageEntity.Fields.messageStatus).set(MessageStatus.ARCHIVING))
                        .add(TABLE.field(BaseEntity.Fields.updateTime).set(new Date())))
                .where(w -> w
                        .add(TABLE.field(BaseEntity.Fields.id).eq(entity.getId()))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.messageStatus), MessageStatus.SUCCESS)
                        .add(TABLE.field(BaseEntity.Fields.updateTime).le(cleanupBefore)))
                .build());
    }

    /**
     * 插入历史记录，重复记录直接忽略
     *
     * @param record 事务消息记录
     */
    private void insertHistoryIfAbsent(TransactionalMessageRecord record) {
        TransactionalMessageHistoryEntity historyEntity = TransactionalMessageEntityMapper.toHistoryEntity(record);
        try {
            if (this.txnMqTransactionalService != null) {
                this.txnMqTransactionalService.nested(() -> this.ezDao.insert(historyEntity));
            } else {
                this.ezDao.insert(historyEntity);
            }
        } catch (DataIntegrityViolationException ex) {
            if (!DuplicateKeyDetector.isDuplicate(ex)) {
                throw ex;
            }
            // 其他实例或历史重试可能已经写入历史表，继续删除主表即可
        }
    }

    /**
     * 删除已归档的主表消息
     *
     * @param entity 已归档事务消息实体
     * @return 删除记录数
     */
    private int deleteArchivedMessage(TransactionalMessageEntity entity) {
        return this.ezDao.ezDelete(EzDelete.delete(TABLE)
                .where(w -> w
                        .add(TABLE.field(BaseEntity.Fields.id).eq(entity.getId()))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.messageStatus), MessageStatus.ARCHIVING))
                .build());
    }

    /**
     * 按复合游标分批查询待回放的成功消息候选标识
     *
     * @param request         回放请求条件
     * @param afterUpdateTime 上一批最后一条记录的更新时间
     * @param afterId         上一批最后一条记录的主键
     * @param limit           最大读取条数
     * @return 待回放消息候选列表
     */
    @Override
    public List<TransactionalMessageRecord> findReplayCandidates(MessageReplayRequest request, Date afterUpdateTime,
                                                                 String afterId, int limit) {
        if (request == null || limit < 1 || request.getMqType() == null
                || request.getStartTime() == null || request.getEndTime() == null) {
            return Collections.emptyList();
        }
        String destination = this.normalizeFilter(request.getDestination());
        String route = this.replayRoute(request);
        String producerCode = this.normalizeFilter(request.getProducerCode());
        EzQuery<TransactionalMessageEntity> query = EzQuery.builder(TransactionalMessageEntity.class)
                .from(TABLE)
                .select(s -> s
                        .add(TABLE.field(BaseEntity.Fields.id))
                        .add(TABLE.field(BaseEntity.Fields.updateTime))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.sendOrder))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.destination))
                        .add(TABLE.field(TransactionalMessageEntity.Fields.route)))
                .where(w -> {
                    w.add(this.replayEnumEquals(TABLE.field(TransactionalMessageEntity.Fields.messageStatus),
                                    MessageStatus.SUCCESS))
                            .add(this.replayEnumEquals(TABLE.field(TransactionalMessageEntity.Fields.mqType),
                                    request.getMqType()))
                            .add(TABLE.field(BaseEntity.Fields.updateTime).ge(request.getStartTime()))
                            .add(TABLE.field(BaseEntity.Fields.updateTime).le(request.getEndTime()));
                    if (destination != null) {
                        w.add(TABLE.field(TransactionalMessageEntity.Fields.destination).eq(destination));
                    }
                    if (route != null) {
                        w.add(TABLE.field(TransactionalMessageEntity.Fields.route).eq(route));
                    }
                    if (producerCode != null) {
                        w.add(TABLE.field(TransactionalMessageEntity.Fields.producerCode).eq(producerCode));
                    }
                    if (afterUpdateTime != null && afterId != null) {
                        w.addGroup(g -> g
                                .add(TABLE.field(BaseEntity.Fields.updateTime).gt(afterUpdateTime))
                                .addGroup(AndOr.OR, eqTime -> eqTime
                                        .add(TABLE.field(BaseEntity.Fields.updateTime).eq(afterUpdateTime))
                                        .add(TABLE.field(BaseEntity.Fields.id).gt(afterId))));
                    } else if (afterUpdateTime != null) {
                        w.add(TABLE.field(BaseEntity.Fields.updateTime).gt(afterUpdateTime));
                    }
                })
                .orderBy(o -> o
                        .add(TABLE.field(BaseEntity.Fields.updateTime))
                        .add(TABLE.field(BaseEntity.Fields.id)))
                .page(1, limit)
                .build();
        List<TransactionalMessageEntity> entities = this.ezDao.query(query);
        if (entities == null || entities.isEmpty()) {
            return Collections.emptyList();
        }
        List<TransactionalMessageRecord> records = new ArrayList<>(entities.size());
        for (TransactionalMessageEntity entity : entities) {
            records.add(TransactionalMessageEntityMapper.toRecord(entity));
        }
        return records;
    }

    /**
     * 在当前事务中将 SUCCESS 消息批量重置为待派发状态
     *
     * <p>由于主表 {@code update_time} 为非空列，SQL 直接将 {@code next_dispatch_time} 赋值为原
     * {@code update_time} 以保持原始发送时序，再将 {@code update_time} 刷新为当前时刻；
     * 其中 {@code next_dispatch_time} 赋值项必须位于 {@code update_time} 之前以兼容 MySQL
     * {@code SET} 从左到右求值语义</p>
     *
     * @param ids              待重置消息主键列表
     * @param nextDispatchTime SPI 兜底派发时间参数（本实现直接使用非空列 {@code update_time}）
     * @return 实际重置成功的记录条数
     */
    @Override
    @Transactional(rollbackFor = Exception.class, propagation = Propagation.MANDATORY)
    public int resetMessagesForReplay(List<String> ids, Date nextDispatchTime) {
        List<String> orderedIds = this.uniqueReplayIds(ids);
        if (orderedIds.isEmpty()) {
            return 0;
        }
        Date now = new Date();
        int totalUpdated = 0;
        for (int start = 0; start < orderedIds.size(); start += MAX_REPLAY_UPDATE_BATCH_SIZE) {
            int end = Math.min(start + MAX_REPLAY_UPDATE_BATCH_SIZE, orderedIds.size());
            List<String> chunk = new ArrayList<>(orderedIds.subList(start, end));
            totalUpdated += this.ezDao.ezUpdate(EzUpdate.update(TABLE)
                    .set(s -> s
                            .add(TABLE.field(TransactionalMessageEntity.Fields.messageStatus).set(MessageStatus.INIT))
                            // next_dispatch_time 必须在 update_time 之前赋值，兼容 MySQL SET 从左到右求值语义
                            .add(TABLE.field(TransactionalMessageEntity.Fields.nextDispatchTime)
                                    .set(TABLE.field(BaseEntity.Fields.updateTime)))
                            .add(TABLE.field(BaseEntity.Fields.updateTime).set(now))
                            .add(TABLE.field(TransactionalMessageEntity.Fields.dispatchOwner).setToNull())
                            .add(TABLE.field(TransactionalMessageEntity.Fields.dispatchToken).setToNull())
                            .add(TABLE.field(TransactionalMessageEntity.Fields.dispatchExpireTime).setToNull()))
                    .where(w -> {
                        w.add(TABLE.field(BaseEntity.Fields.id).in(chunk))
                                .add(TABLE.field(TransactionalMessageEntity.Fields.messageStatus)
                                        .eq(MessageStatus.SUCCESS));
                    })
                    .build());
        }
        return totalUpdated;
    }

    /**
     * 按复合游标分批查询可从历史表回迁到主表的已发送成功消息候选记录
     *
     * @param request         回放请求条件
     * @param afterUpdateTime 上一批最后一条记录的更新时间
     * @param afterId         上一批最后一条记录的主键
     * @param limit           最大读取条数
     * @return 待搬迁的历史表消息候选列表
     */
    @Override
    public List<TransactionalMessageRecord> findHistoryReplayCandidates(MessageReplayRequest request,
                                                                         Date afterUpdateTime,
                                                                         String afterId, int limit) {
        if (request == null || limit < 1 || request.getMqType() == null
                || request.getStartTime() == null || request.getEndTime() == null) {
            return Collections.emptyList();
        }
        String destination = this.normalizeFilter(request.getDestination());
        String route = this.replayRoute(request);
        String producerCode = this.normalizeFilter(request.getProducerCode());
        EntityTable idCheckTable = EntityTable.of(TransactionalMessageEntity.class);
        idCheckTable.setAlias("tm_id");
        EntityTable retryCheckTable = EntityTable.of(TransactionalMessageEntity.class);
        retryCheckTable.setAlias("tm_retry");
        EzQuery<String> existsByIdQuery = EzQuery.builder(String.class)
                .from(idCheckTable)
                .select(s -> s.add(idCheckTable.field(BaseEntity.Fields.id)))
                .where(w -> w.add(idCheckTable.field(BaseEntity.Fields.id)
                        .eq(HISTORY_TABLE.field(BaseEntity.Fields.id))))
                .build();
        EzQuery<String> existsByOriginalRetryQuery = EzQuery.builder(String.class)
                .from(retryCheckTable)
                .select(s -> s.add(retryCheckTable.field(BaseEntity.Fields.id)))
                .where(w -> w
                        .add(retryCheckTable.field(TransactionalMessageEntity.Fields.originalMessageId)
                                .eq(HISTORY_TABLE.field(TransactionalMessageEntity.Fields.originalMessageId)))
                        .add(retryCheckTable.field(TransactionalMessageEntity.Fields.retryCount)
                                .eq(HISTORY_TABLE.field(TransactionalMessageEntity.Fields.retryCount))))
                .build();
        EzQuery<TransactionalMessageHistoryEntity> query = EzQuery.builder(TransactionalMessageHistoryEntity.class)
                .from(HISTORY_TABLE)
                .select(Select.EzSelectBuilder::addAll)
                .where(w -> {
                    w.add(this.replayEnumEquals(HISTORY_TABLE.field(TransactionalMessageEntity.Fields.messageStatus),
                                    MessageStatus.SUCCESS))
                            .add(this.replayEnumEquals(HISTORY_TABLE.field(TransactionalMessageEntity.Fields.mqType),
                                    request.getMqType()))
                            .add(HISTORY_TABLE.field(BaseEntity.Fields.updateTime).ge(request.getStartTime()))
                            .add(HISTORY_TABLE.field(BaseEntity.Fields.updateTime).le(request.getEndTime()));
                    if (destination != null) {
                        w.add(HISTORY_TABLE.field(TransactionalMessageEntity.Fields.destination).eq(destination));
                    }
                    if (route != null) {
                        w.add(HISTORY_TABLE.field(TransactionalMessageEntity.Fields.route).eq(route));
                    }
                    if (producerCode != null) {
                        w.add(HISTORY_TABLE.field(TransactionalMessageEntity.Fields.producerCode).eq(producerCode));
                    }
                    if (afterUpdateTime != null && afterId != null) {
                        w.addGroup(g -> g
                                .add(HISTORY_TABLE.field(BaseEntity.Fields.updateTime).gt(afterUpdateTime))
                                .addGroup(AndOr.OR, eqTime -> eqTime
                                        .add(HISTORY_TABLE.field(BaseEntity.Fields.updateTime).eq(afterUpdateTime))
                                        .add(HISTORY_TABLE.field(BaseEntity.Fields.id).gt(afterId))));
                    } else if (afterUpdateTime != null) {
                        w.add(HISTORY_TABLE.field(BaseEntity.Fields.updateTime).gt(afterUpdateTime));
                    }
                    w.add(existsByIdQuery.notExists());
                    w.add(existsByOriginalRetryQuery.notExists());
                })
                .orderBy(o -> o
                        .add(HISTORY_TABLE.field(BaseEntity.Fields.updateTime))
                        .add(HISTORY_TABLE.field(BaseEntity.Fields.id)))
                .page(1, limit)
                .build();
        List<TransactionalMessageHistoryEntity> entities = this.ezDao.query(query);
        if (entities == null || entities.isEmpty()) {
            return Collections.emptyList();
        }
        List<TransactionalMessageRecord> records = new ArrayList<>(entities.size());
        for (TransactionalMessageHistoryEntity entity : entities) {
            records.add(TransactionalMessageEntityMapper.toRecord(entity));
        }
        return records;
    }

    /**
     * 批量将历史表中的已发送成功消息回迁到主表并重置为待派发状态
     *
     * @param records          待回迁的历史消息记录列表
     * @param nextDispatchTime 原更新时间为空时的兜底下次派发时间
     * @return 实际回迁成功的记录条数
     */
    @Override
    @Transactional(rollbackFor = Exception.class, propagation = Propagation.NESTED)
    public int restoreHistoryMessagesForReplayBatch(List<TransactionalMessageRecord> records, Date nextDispatchTime) {
        if (records == null || records.isEmpty()) {
            return 0;
        }
        List<TransactionalMessageRecord> orderedRecords = this.uniqueReplayCandidates(records);
        if (orderedRecords.isEmpty()) {
            return 0;
        }
        int deleted = 0;
        for (int start = 0; start < orderedRecords.size(); start += MAX_REPLAY_UPDATE_BATCH_SIZE) {
            int end = Math.min(start + MAX_REPLAY_UPDATE_BATCH_SIZE, orderedRecords.size());
            List<TransactionalMessageRecord> recordChunk = new ArrayList<>(orderedRecords.subList(start, end));
            List<String> idChunk = new ArrayList<>(recordChunk.size());
            for (TransactionalMessageRecord record : recordChunk) {
                idChunk.add(record.getId());
            }
            deleted += this.ezDao.ezDelete(EzDelete.delete(HISTORY_TABLE)
                    .where(w -> {
                        w.add(HISTORY_TABLE.field(BaseEntity.Fields.id).in(idChunk))
                                .add(HISTORY_TABLE.field(TransactionalMessageEntity.Fields.messageStatus)
                                        .eq(MessageStatus.SUCCESS));
                    })
                    .build());
        }
        if (deleted == 0) {
            return 0;
        }
        if (deleted != orderedRecords.size()) {
            throw new HistoryReplayBatchFallbackException("Partial history replay claim detected: expected="
                    + orderedRecords.size() + ", deleted=" + deleted);
        }
        Date now = new Date();
        Date targetDispatchTime = nextDispatchTime == null ? now : nextDispatchTime;
        List<TransactionalMessageEntity> entities = new ArrayList<>(orderedRecords.size());
        for (TransactionalMessageRecord record : orderedRecords) {
            entities.add(this.toReplayEntity(record, now, targetDispatchTime));
        }
        for (int start = 0; start < entities.size(); start += MAX_HISTORY_BATCH_INSERT_SIZE) {
            int end = Math.min(start + MAX_HISTORY_BATCH_INSERT_SIZE, entities.size());
            List<TransactionalMessageEntity> entityChunk = new ArrayList<>(entities.subList(start, end));
            this.ezDao.batchInsert(entityChunk);
        }
        return orderedRecords.size();
    }

    /**
     * 单条将历史表中的已发送成功消息回迁到主表并重置为待派发状态
     *
     * @param record           待回迁的历史消息记录
     * @param nextDispatchTime 原更新时间为空时的兜底下次派发时间
     * @return 实际回迁成功的记录条数
     */
    @Override
    @Transactional(rollbackFor = Exception.class, propagation = Propagation.NESTED)
    public int restoreHistoryMessageForReplay(TransactionalMessageRecord record, Date nextDispatchTime) {
        if (record == null || record.getId() == null || record.getId().trim().isEmpty()) {
            return 0;
        }
        int deleted = this.ezDao.ezDelete(EzDelete.delete(HISTORY_TABLE)
                .where(w -> w
                        .add(HISTORY_TABLE.field(BaseEntity.Fields.id).eq(record.getId()))
                        .add(HISTORY_TABLE.field(TransactionalMessageEntity.Fields.messageStatus)
                                .eq(MessageStatus.SUCCESS)))
                .build());
        if (deleted < 1) {
            return 0;
        }
        Date now = new Date();
        Date targetDispatchTime = nextDispatchTime == null ? now : nextDispatchTime;
        TransactionalMessageEntity entity = this.toReplayEntity(record, now, targetDispatchTime);
        this.ezDao.insert(entity);
        return 1;
    }

    /**
     * 按主键升序去重回放候选，便于多批更新遵循稳定的行锁顺序。
     *
     * @param candidates 回放候选消息快照
     * @return 去重后的主键升序候选
     */
    private List<TransactionalMessageRecord> uniqueReplayCandidates(List<TransactionalMessageRecord> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, TransactionalMessageRecord> uniqueCandidates = new TreeMap<>();
        for (TransactionalMessageRecord candidate : candidates) {
            if (candidate != null && candidate.getId() != null && !candidate.getId().trim().isEmpty()) {
                uniqueCandidates.put(candidate.getId(), candidate);
            }
        }
        return new ArrayList<>(uniqueCandidates.values());
    }

    /**
     * 按主键升序去重待重置的消息 ID。
     *
     * @param ids 原始消息主键
     * @return 去重且过滤空值后的主键列表
     */
    private List<String> uniqueReplayIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> uniqueIds = new TreeSet<>();
        for (String id : ids) {
            if (id != null && !id.trim().isEmpty()) {
                uniqueIds.add(id);
            }
        }
        return new ArrayList<>(uniqueIds);
    }

    /**
     * 构造回迁主表待派发消息实体
     *
     * <p>优先保留历史记录原有的 {@code updateTime} 作为 {@code nextDispatchTime}，
     * 仅当原 {@code updateTime} 为空时回退到 {@code fallbackDispatchTime}</p>
     *
     * @param record               历史消息记录
     * @param now                  当前时间
     * @param fallbackDispatchTime 原更新时间为空时的兜底下次派发时间
     * @return 重置为待派发状态的主表实体
     */
    private TransactionalMessageEntity toReplayEntity(TransactionalMessageRecord record, Date now,
                                                      Date fallbackDispatchTime) {
        TransactionalMessageEntity entity = TransactionalMessageEntityMapper.toEntity(record);
        Date resolvedDispatchTime = record.getUpdateTime() != null ? record.getUpdateTime() : fallbackDispatchTime;
        entity.setMessageStatus(MessageStatus.INIT);
        entity.setNextDispatchTime(resolvedDispatchTime);
        entity.setUpdateTime(now);
        entity.setDispatchOwner(null);
        entity.setDispatchToken(null);
        entity.setDispatchExpireTime(null);
        return entity;
    }

    /**
     * 以数据库中的枚举序号筛选回放候选。数字放在左侧，使 ez-mybatis 不为查询注册枚举参数处理器，
     * 避免 MyBatis 一级缓存命中跳过 JDBC 参数绑定时，遗留处理器影响同一事务的后续写入。
     *
     * @param field 按序号存储的枚举字段
     * @param value 要匹配的枚举值
     * @return 枚举序号等值条件
     */
    private Condition replayEnumEquals(EntityField field, Enum<?> value) {
        return ObjArg.of(value.ordinal()).eq(field);
    }

    /**
     * 获取回放路由过滤条件，Kafka 消息键按原值匹配
     *
     * @param request 回放条件
     * @return 路由过滤值
     */
    private String replayRoute(MessageReplayRequest request) {
        return request.getMqType() == MqType.KAFKA
                ? request.getRoute() : this.normalizeFilter(request.getRoute());
    }

    /**
     * 规范化可选文本过滤条件
     *
     * @param value 原始过滤文本
     * @return 去首尾空白后的文本；为空或空白时返回 {@code null}
     */
    private String normalizeFilter(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 将实体生成的主键回写到记录
     *
     * @param record 事务消息记录
     * @param entity 事务消息实体
     */
    private void applyGeneratedIdentity(TransactionalMessageRecord record, TransactionalMessageEntity entity) {
        record.setId(entity.getId());
    }

}
