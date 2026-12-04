package org.rdlinux.transactionalmq.store.ezmybatis.repository;

import org.apache.ibatis.session.Configuration;
import org.junit.Assert;
import org.junit.Test;
import org.rdlinux.ezmybatis.EzMybatisConfig;
import org.rdlinux.ezmybatis.constant.DbType;
import org.rdlinux.ezmybatis.core.EzDelete;
import org.rdlinux.ezmybatis.core.EzMybatisContent;
import org.rdlinux.ezmybatis.core.EzQuery;
import org.rdlinux.ezmybatis.core.EzUpdate;
import org.rdlinux.ezmybatis.core.dao.EzDao;
import org.rdlinux.ezmybatis.core.mapper.EzMapper;
import org.rdlinux.ezmybatis.core.mapper.provider.EzDeleteProvider;
import org.rdlinux.ezmybatis.core.mapper.provider.EzSelectProvider;
import org.rdlinux.ezmybatis.core.mapper.provider.EzUpdateProvider;
import org.rdlinux.ezmybatis.core.sqlstruct.EntityField;
import org.rdlinux.ezmybatis.core.sqlstruct.ObjArg;
import org.rdlinux.ezmybatis.core.sqlstruct.condition.ArgCompareArgCondition;
import org.rdlinux.ezmybatis.core.sqlstruct.condition.ExistsCondition;
import org.rdlinux.ezmybatis.core.sqlstruct.condition.GroupCondition;
import org.rdlinux.ezmybatis.core.sqlstruct.update.UpdateFieldItem;
import org.rdlinux.ezmybatis.core.sqlstruct.update.UpdateItem;
import org.rdlinux.ezmybatis.enumeration.Operator;
import org.rdlinux.ezmybatis.core.validation.SqlStructureOwnershipValidator;
import org.rdlinux.transactionalmq.api.model.MessageReplayRequest;
import org.rdlinux.transactionalmq.common.entity.BaseEntity;
import org.rdlinux.transactionalmq.common.enums.MessageStatus;
import org.rdlinux.transactionalmq.common.enums.MqType;
import org.rdlinux.transactionalmq.core.model.TransactionalMessageRecord;
import org.rdlinux.transactionalmq.core.repository.HistoryReplayBatchFallbackException;
import org.rdlinux.transactionalmq.store.ezmybatis.entity.TransactionalMessageEntity;
import org.rdlinux.transactionalmq.store.ezmybatis.entity.TransactionalMessageHistoryEntity;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * EzMybatis 事务消息仓储查询测试
 */
public class EzMybatisTransactionalMessageRepositoryQueryTest {

    /**
     * 验证最近派发时间查询使用 Date 标量结果并限制为一行。
     *
     * @throws Exception 注入 EzDao 或读取查询对象失败
     */
    @Test
    public void findNextDispatchTimeShouldUseDateScalarAndLimitOne() throws Exception {
        Date expectedTime = new Date(System.currentTimeMillis() + 5000L);
        AtomicReference<EzQuery<?>> capturedQuery = new AtomicReference<EzQuery<?>>();
        EzMybatisTransactionalMessageRepository repository = new EzMybatisTransactionalMessageRepository();
        Field ezDaoField = EzMybatisTransactionalMessageRepository.class.getDeclaredField("ezDao");
        ezDaoField.setAccessible(true);
        ezDaoField.set(repository, new EzDao(this.buildCapturingMapper(capturedQuery, expectedTime)));

        Date actualTime = repository.findNextDispatchTime();

        Assert.assertSame(expectedTime, actualTime);
        Assert.assertNotNull(capturedQuery.get());
        Assert.assertEquals(Date.class, capturedQuery.get().getRetType());
        Assert.assertEquals(1, capturedQuery.get().getSelect().getSelectItems().size());
        Assert.assertEquals(3, capturedQuery.get().getOrderBy().getItems().size());
        Assert.assertEquals(1, capturedQuery.get().getPage().getSize());
        Assert.assertEquals(0, capturedQuery.get().getPage().getSkip());
    }

    /**
     * 验证回放候选查询选择主键、更新时间、投递顺序与 Kafka 键，并构建过滤与复合游标条件。
     *
     * @throws Exception 注入 EzDao 失败
     */
    @Test
    public void findReplayCandidatesShouldBuildLightweightQueryWithFiltersAndCompositeCursor() throws Exception {
        AtomicReference<EzQuery<?>> capturedQuery = new AtomicReference<EzQuery<?>>();
        Date updateTime = new Date(1500L);
        TransactionalMessageEntity entity = new TransactionalMessageEntity();
        entity.setId("msg-2");
        entity.setUpdateTime(updateTime);
        entity.setSendOrder("order-2");
        entity.setDestination("order.topic");
        entity.setRoute("order.route");
        EzMybatisTransactionalMessageRepository repository = this.buildRepository(
                this.buildQueryListMapper(capturedQuery, Collections.singletonList(entity)));
        MessageReplayRequest request = new MessageReplayRequest()
                .setMqType(MqType.KAFKA)
                .setStartTime(new Date(1000L))
                .setEndTime(new Date(2000L))
                .setDestination("order.topic")
                .setRoute("order.route")
                .setProducerCode("order-producer");

        List<TransactionalMessageRecord> records = repository.findReplayCandidates(request,
                new Date(1200L), "msg-1", 200);

        Assert.assertEquals(1, records.size());
        Assert.assertEquals("msg-2", records.get(0).getId());
        Assert.assertEquals(updateTime, records.get(0).getUpdateTime());
        Assert.assertEquals("order-2", records.get(0).getSendOrder());
        Assert.assertEquals("order.topic", records.get(0).getDestination());
        Assert.assertEquals("order.route", records.get(0).getRoute());
        EzQuery<?> query = capturedQuery.get();
        Assert.assertNotNull(query);
        Assert.assertEquals(5, query.getSelect().getSelectItems().size());
        Assert.assertEquals(200, query.getPage().getSize());
        Assert.assertEquals(0, query.getPage().getSkip());
        Assert.assertEquals(2, query.getOrderBy().getItems().size());
        Assert.assertEquals(8, query.getWhere().getConditions().size());
        Assert.assertTrue(query.getWhere().getConditions().get(7) instanceof GroupCondition);
    }

    /**
     * 验证批量回放按主键 IN 条件分片，并仅重置 SUCCESS 消息。
     *
     * @throws Exception 注入 EzDao 失败
     */
    @Test
    public void resetMessagesForReplayShouldUseIdInAndChunkLargeLists() throws Exception {
        List<EzUpdate> capturedUpdates = new ArrayList<EzUpdate>();
        EzMybatisTransactionalMessageRepository repository = this.buildRepository(
                this.buildUpdateMapper(capturedUpdates, 10));
        List<String> ids = new ArrayList<String>(505);
        for (int index = 502; index >= 0; index--) {
            ids.add(String.format("msg-%04d", index));
        }
        ids.add("msg-0001");
        ids.add(" ");
        ids.add(null);

        int updated = repository.resetMessagesForReplay(ids, new Date(3000L));

        Assert.assertEquals(20, updated);
        Assert.assertEquals(2, capturedUpdates.size());
        DbType[] dialects = {
                DbType.MYSQL, DbType.POSTGRE_SQL, DbType.GAUSSDB, DbType.ORACLE, DbType.DM, DbType.SQL_SERVER
        };
        for (EzUpdate update : capturedUpdates) {
            SqlStructureOwnershipValidator.validate(update);
            List<UpdateItem> setItems = update.getSet().getItems();
            Assert.assertEquals(6, setItems.size());
            Assert.assertEquals(2, update.getWhere().getConditions().size());
            ArgCompareArgCondition idCondition =
                    (ArgCompareArgCondition) update.getWhere().getConditions().get(0);
            Assert.assertEquals(BaseEntity.Fields.id, ((EntityField) idCondition.getLeftValue()).getField());
            Assert.assertEquals(Operator.in, idCondition.getOperator());
            Assert.assertEquals(capturedUpdates.get(0) == update ? 500 : 3,
                    idCondition.getRightValues().size());
            ArgCompareArgCondition statusCondition =
                    (ArgCompareArgCondition) update.getWhere().getConditions().get(1);
            Assert.assertEquals(TransactionalMessageEntity.Fields.messageStatus,
                    ((EntityField) statusCondition.getLeftValue()).getField());
            Assert.assertEquals(MessageStatus.SUCCESS, ((ObjArg) statusCondition.getRightValue()).getArg());

            int nextDispatchIdx = -1;
            int updateTimeIdx = -1;
            for (int index = 0; index < setItems.size(); index++) {
                UpdateFieldItem fieldItem = (UpdateFieldItem) setItems.get(index);
                if (TransactionalMessageEntity.Fields.nextDispatchTime.equals(fieldItem.getField())) {
                    nextDispatchIdx = index;
                    Assert.assertTrue(fieldItem.getValue() instanceof EntityField);
                    Assert.assertEquals(BaseEntity.Fields.updateTime,
                            ((EntityField) fieldItem.getValue()).getField());
                } else if (BaseEntity.Fields.updateTime.equals(fieldItem.getField())) {
                    updateTimeIdx = index;
                    Assert.assertTrue(fieldItem.getValue() instanceof ObjArg);
                    Assert.assertTrue(((ObjArg) fieldItem.getValue()).getArg() instanceof Date);
                }
            }
            Assert.assertTrue(nextDispatchIdx >= 0);
            Assert.assertTrue(updateTimeIdx > nextDispatchIdx);

            for (DbType dialect : dialects) {
                String updateSql = this.generateUpdateSql(update, dialect);
                String upperSql = updateSql.replaceAll("\\s+", " ").toUpperCase();
                int setPos = upperSql.indexOf("SET ");
                int wherePos = upperSql.indexOf(" WHERE ");
                Assert.assertTrue("Dialect " + dialect + " update SQL: " + updateSql, setPos > 0 && wherePos > setPos);
                String setClause = upperSql.substring(setPos, wherePos);
                int nextAssignPos = setClause.indexOf("NEXT_DISPATCH_TIME");
                int updateAssignPos = setClause.indexOf(", ", nextAssignPos);
                Assert.assertTrue("Dialect " + dialect + " SET clause: " + setClause, nextAssignPos >= 0);
                Assert.assertTrue("Dialect " + dialect + " SET clause: " + setClause, updateAssignPos > nextAssignPos);
                String nextAssignment = setClause.substring(nextAssignPos, updateAssignPos);
                Assert.assertTrue("Dialect " + dialect + " next_dispatch_time assignment: " + nextAssignment,
                        nextAssignment.contains("UPDATE_TIME"));
                String remainingSetClause = setClause.substring(updateAssignPos);
                Assert.assertTrue("Dialect " + dialect + " remaining SET clause: " + remainingSetClause,
                        remainingSetClause.contains("UPDATE_TIME"));
                Assert.assertTrue("Dialect " + dialect + " WHERE clause: " + upperSql,
                        upperSql.contains(" IN "));
                Assert.assertFalse("Dialect " + dialect + " WHERE clause: " + upperSql,
                        upperSql.contains("SEND_ORDER"));
            }
        }
        Assert.assertEquals(0, repository.resetMessagesForReplay(Arrays.asList(null, "  "), new Date(3000L)));
    }

    /**
     * 验证批量标记派发成功和派发失败内部按主键升序更新，且不修改调用方原始列表顺序。
     *
     * @throws Exception 注入 EzDao 失败
     */
    @Test
    public void markDispatchSuccessAndFailedShouldUpdateInAscendingIdOrder() throws Exception {
        List<EzUpdate> successUpdates = new ArrayList<EzUpdate>();
        EzMybatisTransactionalMessageRepository successRepo = this.buildRepository(
                this.buildUpdateMapper(successUpdates, 1));
        TransactionalMessageRecord r3 = new TransactionalMessageRecord();
        r3.setId("msg-3");
        r3.setDispatchToken("t-3");
        TransactionalMessageRecord r1 = new TransactionalMessageRecord();
        r1.setId("msg-1");
        r1.setDispatchToken("t-1");
        TransactionalMessageRecord r2 = new TransactionalMessageRecord();
        r2.setId("msg-2");
        r2.setDispatchToken("t-2");
        List<TransactionalMessageRecord> input = new ArrayList<TransactionalMessageRecord>(Arrays.asList(r3, r1, r2));

        successRepo.markDispatchSuccess(input);

        Assert.assertEquals(3, successUpdates.size());
        Assert.assertEquals(Arrays.asList("msg-1", "msg-2", "msg-3"), this.extractWhereIds(successUpdates));
        Assert.assertEquals("msg-3", input.get(0).getId());

        List<EzUpdate> failedUpdates = new ArrayList<EzUpdate>();
        EzMybatisTransactionalMessageRepository failedRepo = this.buildRepository(
                this.buildUpdateMapper(failedUpdates, 1));
        failedRepo.markDispatchFailed(input);

        Assert.assertEquals(3, failedUpdates.size());
        Assert.assertEquals(Arrays.asList("msg-1", "msg-2", "msg-3"), this.extractWhereIds(failedUpdates));
        Assert.assertEquals("msg-3", input.get(0).getId());
    }

    /**
     * 验证历史表回放候选查询构建双 NOT EXISTS 子查询、独立别名、游标与分页条件，并能生成合法 SQL。
     *
     * @throws Exception 注入 EzDao 失败
     */
    @Test
    public void findHistoryReplayCandidatesShouldBuildNotExistsSubqueriesAndValidSql() throws Exception {
        AtomicReference<EzQuery<?>> capturedQuery = new AtomicReference<>();
        Date updateTime = new Date(1500L);
        TransactionalMessageHistoryEntity entity = new TransactionalMessageHistoryEntity();
        entity.setId("his-2");
        entity.setCreateTime(new Date(1000L));
        entity.setUpdateTime(updateTime);
        entity.setMqType(MqType.KAFKA);
        entity.setMessageStatus(MessageStatus.SUCCESS);
        entity.setPayloadText("{\"order\":2}");
        entity.setHeadersJson("{\"trace\":\"t-2\"}");
        entity.setOriginalMessageId("orig-2");
        entity.setRetryCount(1);
        entity.setConsumerCode("c-1");
        entity.setLastError("err");
        entity.setParentId("p-1");
        entity.setRootId("r-1");
        EzMybatisTransactionalMessageRepository repository = this.buildRepository(
                this.buildHistoryQueryListMapper(capturedQuery, Collections.singletonList(entity)));
        MessageReplayRequest request = new MessageReplayRequest()
                .setMqType(MqType.KAFKA)
                .setStartTime(new Date(1000L))
                .setEndTime(new Date(2000L))
                .setDestination("order.topic")
                .setRoute("order.route")
                .setProducerCode("order-producer");

        List<TransactionalMessageRecord> records = repository.findHistoryReplayCandidates(request,
                new Date(1200L), "his-1", 200);

        Assert.assertEquals(1, records.size());
        Assert.assertEquals("his-2", records.get(0).getId());
        Assert.assertEquals("{\"order\":2}", records.get(0).getPayloadText());
        Assert.assertEquals("t-2", records.get(0).getHeaders().get("trace"));
        Assert.assertEquals("orig-2", records.get(0).getOriginalMessageId());
        Assert.assertEquals(Integer.valueOf(1), records.get(0).getRetryCount());

        EzQuery<?> query = capturedQuery.get();
        Assert.assertNotNull(query);
        Assert.assertEquals(TransactionalMessageHistoryEntity.class, query.getRetType());
        Assert.assertEquals("tmh", query.getFrom().getTable().getAlias());
        Assert.assertEquals(200, query.getPage().getSize());
        Assert.assertEquals(0, query.getPage().getSkip());
        Assert.assertEquals(2, query.getOrderBy().getItems().size());
        Assert.assertEquals(10, query.getWhere().getConditions().size());
        Assert.assertTrue(query.getWhere().getConditions().get(0) instanceof ArgCompareArgCondition);
        ArgCompareArgCondition statusCondition = (ArgCompareArgCondition) query.getWhere().getConditions().get(0);
        Assert.assertEquals(Integer.valueOf(MessageStatus.SUCCESS.ordinal()),
                ((ObjArg) statusCondition.getLeftValue()).getArg());
        Assert.assertEquals(TransactionalMessageEntity.Fields.messageStatus,
                ((EntityField) statusCondition.getRightValue()).getField());
        Assert.assertTrue(query.getWhere().getConditions().get(7) instanceof GroupCondition);
        Assert.assertTrue(query.getWhere().getConditions().get(8) instanceof ExistsCondition);
        Assert.assertTrue(query.getWhere().getConditions().get(9) instanceof ExistsCondition);

        ExistsCondition idExists = (ExistsCondition) query.getWhere().getConditions().get(8);
        ExistsCondition retryExists = (ExistsCondition) query.getWhere().getConditions().get(9);
        Assert.assertTrue(idExists.isNot());
        Assert.assertTrue(retryExists.isNot());
        Assert.assertNull(idExists.getQuery().getPage());
        Assert.assertNull(retryExists.getQuery().getPage());
        Assert.assertEquals(1, idExists.getQuery().getSelect().getSelectItems().size());
        Assert.assertEquals(1, retryExists.getQuery().getSelect().getSelectItems().size());
        Assert.assertEquals("tm_id", idExists.getQuery().getFrom().getTable().getAlias());
        Assert.assertEquals("tm_retry", retryExists.getQuery().getFrom().getTable().getAlias());

        SqlStructureOwnershipValidator.validate(query);
        DbType[] dialects = {
                DbType.MYSQL, DbType.POSTGRE_SQL, DbType.GAUSSDB, DbType.ORACLE, DbType.DM, DbType.SQL_SERVER
        };
        for (DbType dialect : dialects) {
            String generatedSql = this.generateQuerySql(query, dialect);
            String normalizedSql = generatedSql.replaceAll("\\s+", " ").toUpperCase();
            Assert.assertTrue("Dialect " + dialect + " SQL: " + generatedSql,
                    normalizedSql.contains("NOT EXISTS"));
            Assert.assertTrue("Dialect " + dialect + " SQL: " + generatedSql, generatedSql.contains("tmh"));
            Assert.assertTrue("Dialect " + dialect + " SQL: " + generatedSql, generatedSql.contains("tm_id"));
            Assert.assertTrue("Dialect " + dialect + " SQL: " + generatedSql, generatedSql.contains("tm_retry"));
        }

        Assert.assertTrue(repository.findHistoryReplayCandidates(null, null, null, 10).isEmpty());
        Assert.assertTrue(repository.findHistoryReplayCandidates(request, null, null, 0).isEmpty());
    }

    /**
     * 验证历史消息批量搬迁按 50 条分片调用 batchInsert 且在五种方言下生成合法删除 SQL。
     *
     * @throws Exception 注入 EzDao 失败
     */
    @Test
    public void restoreHistoryMessagesForReplayBatchShouldChunkInsertByFiftyAndGenerateDeleteSqlForAllDialects()
            throws Exception {
        List<EzDelete> capturedDeletes = new ArrayList<>();
        List<Collection<?>> capturedBatchInserts = new ArrayList<>();
        EzMybatisTransactionalMessageRepository repository = this.buildRepository(
                this.buildHistoryRestoreMapper(capturedDeletes, capturedBatchInserts, null, 200));
        List<TransactionalMessageRecord> records = new ArrayList<>(200);
        for (int index = 0; index < 200; index++) {
            String id = String.format("his-%03d", index);
            records.add(this.buildHistoryRecord(id, "orig-" + id, 0));
        }

        int restored = repository.restoreHistoryMessagesForReplayBatch(records, new Date(6000L));

        Assert.assertEquals(200, restored);
        Assert.assertEquals(1, capturedDeletes.size());
        SqlStructureOwnershipValidator.validate(capturedDeletes.get(0));
        Assert.assertEquals(4, capturedBatchInserts.size());
        for (Collection<?> chunk : capturedBatchInserts) {
            Assert.assertEquals(50, chunk.size());
        }
        DbType[] dialects = {
                DbType.MYSQL, DbType.POSTGRE_SQL, DbType.GAUSSDB, DbType.ORACLE, DbType.DM, DbType.SQL_SERVER
        };
        for (DbType dialect : dialects) {
            String deleteSql = this.generateDeleteSql(capturedDeletes.get(0), dialect);
            Assert.assertTrue("Dialect " + dialect + " delete SQL: " + deleteSql,
                    deleteSql.toUpperCase().contains("TXN_MESSAGE_HISTORY"));
        }
    }

    /**
     * 验证历史消息批量搬迁在全量抢占成功、0 删除和部分删除场景下的行为。
     *
     * @throws Exception 注入 EzDao 失败
     */
    @Test
    public void restoreHistoryMessagesForReplayBatchShouldHandleAllZeroAndPartialClaims() throws Exception {
        List<EzDelete> capturedDeletes = new ArrayList<>();
        List<Collection<?>> capturedBatchInserts = new ArrayList<>();
        EzMybatisTransactionalMessageRepository fullRepo = this.buildRepository(
                this.buildHistoryRestoreMapper(capturedDeletes, capturedBatchInserts, null, 2));

        TransactionalMessageRecord r2 = this.buildHistoryRecord("his-2", "orig-2", 2);
        r2.setUpdateTime(null);
        TransactionalMessageRecord r1 = this.buildHistoryRecord("his-1", "orig-1", 0);
        r1.setUpdateTime(new Date(2000L));
        TransactionalMessageRecord dup = this.buildHistoryRecord("his-1", "orig-1", 0);
        TransactionalMessageRecord blank = new TransactionalMessageRecord().setId(" ");
        Date fallbackDispatchTime = new Date(5000L);
        long beforeCall = System.currentTimeMillis();

        int restored = fullRepo.restoreHistoryMessagesForReplayBatch(
                Arrays.asList(r2, null, blank, r1, dup), fallbackDispatchTime);

        Assert.assertEquals(2, restored);
        Assert.assertEquals(1, capturedDeletes.size());
        SqlStructureOwnershipValidator.validate(capturedDeletes.get(0));
        Assert.assertEquals(1, capturedBatchInserts.size());
        List<?> inserted = new ArrayList<>(capturedBatchInserts.get(0));
        Assert.assertEquals(2, inserted.size());
        TransactionalMessageEntity first = (TransactionalMessageEntity) inserted.get(0);
        TransactionalMessageEntity second = (TransactionalMessageEntity) inserted.get(1);
        Assert.assertEquals("his-1", first.getId());
        Assert.assertEquals("his-2", second.getId());
        Assert.assertEquals(MessageStatus.INIT, first.getMessageStatus());
        Assert.assertEquals(new Date(2000L), first.getNextDispatchTime());
        Assert.assertTrue(first.getUpdateTime().getTime() >= beforeCall);
        Assert.assertEquals(fallbackDispatchTime, second.getNextDispatchTime());
        Assert.assertTrue(second.getUpdateTime().getTime() >= beforeCall);
        Assert.assertNull(first.getDispatchOwner());
        Assert.assertNull(first.getDispatchToken());
        Assert.assertNull(first.getDispatchExpireTime());
        Assert.assertEquals("payload-his-1", first.getPayloadText());
        Assert.assertEquals("orig-1", first.getOriginalMessageId());
        Assert.assertEquals("consumer-his-1", first.getConsumerCode());
        Assert.assertEquals("parent-his-1", first.getParentId());
        Assert.assertEquals("root-his-1", first.getRootId());

        List<EzDelete> zeroDeletes = new ArrayList<>();
        List<Collection<?>> zeroInserts = new ArrayList<>();
        EzMybatisTransactionalMessageRepository zeroRepo = this.buildRepository(
                this.buildHistoryRestoreMapper(zeroDeletes, zeroInserts, null, 0));
        Assert.assertEquals(0, zeroRepo.restoreHistoryMessagesForReplayBatch(
                Arrays.asList(r1, r2), fallbackDispatchTime));
        Assert.assertEquals(1, zeroDeletes.size());
        Assert.assertTrue(zeroInserts.isEmpty());

        List<EzDelete> partialDeletes = new ArrayList<>();
        List<Collection<?>> partialInserts = new ArrayList<>();
        EzMybatisTransactionalMessageRepository partialRepo = this.buildRepository(
                this.buildHistoryRestoreMapper(partialDeletes, partialInserts, null, 1));
        try {
            partialRepo.restoreHistoryMessagesForReplayBatch(Arrays.asList(r1, r2), fallbackDispatchTime);
            Assert.fail("Partial delete should throw HistoryReplayBatchFallbackException");
        } catch (HistoryReplayBatchFallbackException expected) {
            Assert.assertTrue(partialInserts.isEmpty());
        }
    }

    /**
     * 验证单条历史消息搬迁在抢占成功与 0 删除场景下的字段映射、原发送时间保留与兜底插入调用。
     *
     * @throws Exception 注入 EzDao 失败
     */
    @Test
    public void restoreHistoryMessageForReplayShouldPreserveFieldsAndSkipZeroDelete() throws Exception {
        List<EzDelete> capturedDeletes = new ArrayList<>();
        List<Object> capturedInserts = new ArrayList<>();
        EzMybatisTransactionalMessageRepository successRepo = this.buildRepository(
                this.buildHistoryRestoreMapper(capturedDeletes, null, capturedInserts, 1));
        TransactionalMessageRecord record = this.buildHistoryRecord("his-9", "orig-9", 3);
        Date fallbackDispatchTime = new Date(8000L);
        long beforeCall = System.currentTimeMillis();

        int restored = successRepo.restoreHistoryMessageForReplay(record, fallbackDispatchTime);

        Assert.assertEquals(1, restored);
        Assert.assertEquals(1, capturedDeletes.size());
        SqlStructureOwnershipValidator.validate(capturedDeletes.get(0));
        Assert.assertEquals(1, capturedInserts.size());
        TransactionalMessageEntity entity = (TransactionalMessageEntity) capturedInserts.get(0);
        Assert.assertEquals("his-9", entity.getId());
        Assert.assertEquals(MessageStatus.INIT, entity.getMessageStatus());
        Assert.assertEquals(new Date(2000L), entity.getNextDispatchTime());
        Assert.assertTrue(entity.getUpdateTime().getTime() >= beforeCall);
        Assert.assertNull(entity.getDispatchOwner());
        Assert.assertNull(entity.getDispatchToken());
        Assert.assertNull(entity.getDispatchExpireTime());
        Assert.assertEquals("payload-his-9", entity.getPayloadText());
        Assert.assertEquals("orig-9", entity.getOriginalMessageId());
        Assert.assertEquals(Integer.valueOf(3), entity.getRetryCount());
        Assert.assertEquals("err-his-9", entity.getLastError());
        Assert.assertEquals("parent-his-9", entity.getParentId());
        Assert.assertEquals("root-his-9", entity.getRootId());

        TransactionalMessageRecord nullUpdateRecord = this.buildHistoryRecord("his-10", "orig-10", 0);
        nullUpdateRecord.setUpdateTime(null);
        Assert.assertEquals(1, successRepo.restoreHistoryMessageForReplay(nullUpdateRecord, fallbackDispatchTime));
        TransactionalMessageEntity fallbackEntity = (TransactionalMessageEntity) capturedInserts.get(1);
        Assert.assertEquals(fallbackDispatchTime, fallbackEntity.getNextDispatchTime());

        List<EzDelete> zeroDeletes = new ArrayList<>();
        List<Object> zeroInserts = new ArrayList<>();
        EzMybatisTransactionalMessageRepository zeroRepo = this.buildRepository(
                this.buildHistoryRestoreMapper(zeroDeletes, null, zeroInserts, 0));
        Assert.assertEquals(0, zeroRepo.restoreHistoryMessageForReplay(record, fallbackDispatchTime));
        Assert.assertEquals(1, zeroDeletes.size());
        Assert.assertTrue(zeroInserts.isEmpty());
        Assert.assertEquals(0, zeroRepo.restoreHistoryMessageForReplay(null, fallbackDispatchTime));
    }

    /**
     * 构造注入指定代理 Mapper 的事务消息仓储。
     *
     * @param mapper EzMapper 代理
     * @return 事务消息仓储
     * @throws Exception 反射注入失败
     */
    private EzMybatisTransactionalMessageRepository buildRepository(EzMapper mapper) throws Exception {
        EzMybatisTransactionalMessageRepository repository = new EzMybatisTransactionalMessageRepository();
        Field ezDaoField = EzMybatisTransactionalMessageRepository.class.getDeclaredField("ezDao");
        ezDaoField.setAccessible(true);
        ezDaoField.set(repository, new EzDao(mapper));
        return repository;
    }

    /**
     * 构建捕获 query 参数并返回列表的 EzMapper 代理。
     *
     * @param capturedQuery 捕获查询对象的引用
     * @param result        查询返回结果
     * @return EzMapper 代理
     */
    private EzMapper buildQueryListMapper(AtomicReference<EzQuery<?>> capturedQuery,
                                          List<TransactionalMessageEntity> result) {
        return (EzMapper) Proxy.newProxyInstance(EzMapper.class.getClassLoader(), new Class<?>[]{EzMapper.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("query".equals(method.getName())) {
                            capturedQuery.set((EzQuery<?>) args[0]);
                            return result;
                        }
                        throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    /**
     * 构建捕获 ezUpdate 参数的 EzMapper 代理。
     *
     * @param capturedUpdates 捕获更新对象的集合
     * @param updateCount     每次更新返回值
     * @return EzMapper 代理
     */
    private EzMapper buildUpdateMapper(List<EzUpdate> capturedUpdates, int updateCount) {
        return (EzMapper) Proxy.newProxyInstance(EzMapper.class.getClassLoader(), new Class<?>[]{EzMapper.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("ezUpdate".equals(method.getName())) {
                            capturedUpdates.add((EzUpdate) args[0]);
                            return updateCount;
                        }
                        throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    /**
     * 构建捕获 queryOne 参数并返回指定日期的 EzMapper 代理。
     *
     * @param capturedQuery 捕获查询对象的引用
     * @param expectedTime  查询返回时间
     * @return EzMapper 代理
     */
    private EzMapper buildCapturingMapper(AtomicReference<EzQuery<?>> capturedQuery, Date expectedTime) {
        return (EzMapper) Proxy.newProxyInstance(EzMapper.class.getClassLoader(), new Class<?>[]{EzMapper.class},
                new InvocationHandler() {
                    /**
                     * 捕获仓储生成的查询对象并返回预设时间。
                     *
                     * @param proxy 代理对象
                     * @param method 被调用的方法
                     * @param args 方法参数
                     * @return 查询结果
                     */
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("queryOne".equals(method.getName())) {
                            capturedQuery.set((EzQuery<?>) args[0]);
                            return expectedTime;
                        }
                        throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    /**
     * 构建包含完整链路字段的历史消息测试记录。
     *
     * @param id                消息主键
     * @param originalMessageId 原始消息主键
     * @param retryCount        重试次数
     * @return 历史消息记录
     */
    private TransactionalMessageRecord buildHistoryRecord(String id, String originalMessageId, int retryCount) {
        TransactionalMessageRecord record = new TransactionalMessageRecord();
        record.setId(id);
        record.setCreateTime(new Date(1000L));
        record.setUpdateTime(new Date(2000L));
        record.setMessageKey("key-" + id);
        record.setProducerCode("producer-" + id);
        record.setMqType(MqType.KAFKA);
        record.setDestination("topic-" + id);
        record.setRoute("route-" + id);
        record.setShardingKey("shard-" + id);
        record.setPayloadText("payload-" + id);
        record.setHeaders(Collections.singletonMap("trace", id));
        record.setBizKey("biz-" + id);
        record.setMessageStatus(MessageStatus.SUCCESS);
        record.setOriginalMessageId(originalMessageId);
        record.setRetryCount(retryCount);
        record.setConsumerCode("consumer-" + id);
        record.setLastError("err-" + id);
        record.setParentId("parent-" + id);
        record.setRootId("root-" + id);
        record.setDispatchOwner("owner-old");
        record.setDispatchToken("token-old");
        record.setDispatchExpireTime(new Date(9999L));
        return record;
    }

    /**
     * 构建捕获 query 参数并返回历史实体列表的 EzMapper 代理。
     *
     * @param capturedQuery 捕获查询对象的引用
     * @param result        查询返回结果
     * @return EzMapper 代理
     */
    private EzMapper buildHistoryQueryListMapper(AtomicReference<EzQuery<?>> capturedQuery,
                                                 List<TransactionalMessageHistoryEntity> result) {
        return (EzMapper) Proxy.newProxyInstance(EzMapper.class.getClassLoader(), new Class<?>[]{EzMapper.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("query".equals(method.getName())) {
                            capturedQuery.set((EzQuery<?>) args[0]);
                            return result;
                        }
                        throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    /**
     * 构建捕获历史表删除和主表插入调用的 EzMapper 代理。
     *
     * @param capturedDeletes      捕获删除对象的集合
     * @param capturedBatchInserts 捕获批量插入集合的集合
     * @param capturedInserts      捕获单条插入实体的集合
     * @param deleteCount          每次删除返回值
     * @return EzMapper 代理
     */
    private EzMapper buildHistoryRestoreMapper(List<EzDelete> capturedDeletes,
                                               List<Collection<?>> capturedBatchInserts,
                                               List<Object> capturedInserts,
                                               int deleteCount) {
        return (EzMapper) Proxy.newProxyInstance(EzMapper.class.getClassLoader(), new Class<?>[]{EzMapper.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("ezDelete".equals(name)) {
                            capturedDeletes.add((EzDelete) args[0]);
                            return deleteCount;
                        }
                        if ("batchInsert".equals(name)) {
                            if (capturedBatchInserts != null) {
                                capturedBatchInserts.add((Collection<?>) args[0]);
                            }
                            return ((Collection<?>) args[0]).size();
                        }
                        if ("insert".equals(name)) {
                            if (capturedInserts != null) {
                                capturedInserts.add(args[0]);
                            }
                            return 1;
                        }
                        throw new UnsupportedOperationException(name);
                    }
                });
    }

    /**
     * 使用 ez-mybatis SQL 生成器生成查询 SQL。
     *
     * @param query  查询对象
     * @param dbType 数据库类型
     * @return 生成的 SQL 字符串
     */
    private String generateQuerySql(EzQuery<?> query, DbType dbType) {
        Configuration configuration = new Configuration();
        EzMybatisConfig config = new EzMybatisConfig(configuration);
        config.setDbType(dbType);
        EzMybatisContent.init(config);
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("mp_configuration", configuration);
            params.put("mp", query);
            return new EzSelectProvider().query(params);
        } finally {
            EzMybatisContent.destroy(configuration);
        }
    }

    /**
     * 提取每个单行 EzUpdate 的 WHERE 主键值列表。
     *
     * @param updates 捕获的更新对象列表
     * @return 主键值列表
     */
    private List<String> extractWhereIds(List<EzUpdate> updates) {
        List<String> ids = new ArrayList<String>(updates.size());
        for (EzUpdate update : updates) {
            ArgCompareArgCondition idCondition = (ArgCompareArgCondition) update.getWhere().getConditions().get(0);
            ids.add((String) ((ObjArg) idCondition.getRightValue()).getArg());
        }
        return ids;
    }

    /**
     * 使用 ez-mybatis SQL 生成器生成更新 SQL。
     *
     * @param update 更新对象
     * @param dbType 数据库类型
     * @return 生成的 SQL 字符串
     */
    private String generateUpdateSql(EzUpdate update, DbType dbType) {
        Configuration configuration = new Configuration();
        EzMybatisConfig config = new EzMybatisConfig(configuration);
        config.setDbType(dbType);
        EzMybatisContent.init(config);
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("mp_configuration", configuration);
            params.put("mp", update);
            return new EzUpdateProvider().updateByEzUpdate(params);
        } finally {
            EzMybatisContent.destroy(configuration);
        }
    }

    /**
     * 使用 ez-mybatis SQL 生成器生成删除 SQL。
     *
     * @param delete 删除对象
     * @param dbType 数据库类型
     * @return 生成的 SQL 字符串
     */
    private String generateDeleteSql(EzDelete delete, DbType dbType) {
        Configuration configuration = new Configuration();
        EzMybatisConfig config = new EzMybatisConfig(configuration);
        config.setDbType(dbType);
        EzMybatisContent.init(config);
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("mp_configuration", configuration);
            params.put("mp", delete);
            return new EzDeleteProvider().deleteByEzDelete(params);
        } finally {
            EzMybatisContent.destroy(configuration);
        }
    }
}
