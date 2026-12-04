package org.rdlinux.transactionalmq.store.ezmybatis.repository;

import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;
import org.rdlinux.ezmybatis.core.EzDelete;
import org.rdlinux.ezmybatis.core.EzQuery;
import org.rdlinux.ezmybatis.core.EzUpdate;
import org.rdlinux.ezmybatis.core.dao.EzDao;
import org.rdlinux.ezmybatis.core.sqlstruct.EntityField;
import org.rdlinux.ezmybatis.core.sqlstruct.ObjArg;
import org.rdlinux.ezmybatis.core.sqlstruct.Operand;
import org.rdlinux.ezmybatis.core.sqlstruct.condition.ArgCompareArgCondition;
import org.rdlinux.ezmybatis.core.sqlstruct.table.EntityTable;
import org.rdlinux.ezmybatis.core.sqlstruct.update.UpdateFieldItem;
import org.rdlinux.ezmybatis.core.sqlstruct.update.UpdateItem;
import org.rdlinux.ezmybatis.enumeration.Operator;
import org.rdlinux.transactionalmq.api.model.MessageReplayRequest;
import org.rdlinux.transactionalmq.api.producer.TransactionalMessageSender;
import org.rdlinux.transactionalmq.api.serialize.MessagePayloadSerializer;
import org.rdlinux.transactionalmq.common.entity.BaseEntity;
import org.rdlinux.transactionalmq.common.enums.MessageStatus;
import org.rdlinux.transactionalmq.common.enums.MqType;
import org.rdlinux.transactionalmq.core.model.DispatchMessage;
import org.rdlinux.transactionalmq.core.model.TransactionalMessageRecord;
import org.rdlinux.transactionalmq.core.mq.MqProducerAdapter;
import org.rdlinux.transactionalmq.core.mq.MqProducerRouter;
import org.rdlinux.transactionalmq.core.repository.TransactionalMessageRepository;
import org.rdlinux.transactionalmq.core.service.DuplicateKeyDetector;
import org.rdlinux.transactionalmq.core.service.MessageDispatchWakeupService;
import org.rdlinux.transactionalmq.core.service.MessagePublishService;
import org.rdlinux.transactionalmq.core.service.TxnMqTransactionalService;
import org.rdlinux.transactionalmq.store.ezmybatis.entity.TransactionalMessageEntity;
import org.rdlinux.transactionalmq.store.ezmybatis.entity.TransactionalMessageHistoryEntity;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Type;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 消息回放与历史归档事务传播、保存点回滚及并发回退测试。
 */
public class MessageReplayTransactionTest {

    /**
     * 场景1：无事务直接调用带代理的 replay 重载方法必须抛出 IllegalTransactionStateException。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void replayWithoutTransactionShouldThrowIllegalTransactionStateException() throws Exception {
        TestHarness harness = this.createHarness("replay_no_tx", false, false);
        Date startTime = new Date(1000L);
        Date endTime = new Date(5000L);

        try {
            harness.publishService.replay(MqType.KAFKA, startTime, endTime);
            Assert.fail("无事务调用 replay(MqType, Date, Date) 应抛出 IllegalTransactionStateException");
        } catch (IllegalTransactionStateException expected) {
            Assert.assertNotNull(expected.getMessage());
        }

        try {
            harness.publishService.replay(new MessageReplayRequest()
                    .setMqType(MqType.KAFKA)
                    .setStartTime(startTime)
                    .setEndTime(endTime));
            Assert.fail("无事务调用 replay(MessageReplayRequest) 应抛出 IllegalTransactionStateException");
        } catch (IllegalTransactionStateException expected) {
            Assert.assertNotNull(expected.getMessage());
        }
        Assert.assertEquals(0, harness.wakeupCount.get());
    }

    /**
     * 场景2：无事务直接调用代理 resetMessagesForReplay 必须报错，且外层提交但回放条数为 0 时不唤醒派发线程。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void resetWithoutTransactionShouldThrowAndZeroReplayShouldNotWakeup() throws Exception {
        TestHarness harness = this.createHarness("replay_zero_and_reset_no_tx", false, false);
        try {
            harness.repository.resetMessagesForReplay(Collections.singletonList("id-1"), new Date(2000L));
            Assert.fail("无事务调用 resetMessagesForReplay 应抛出 IllegalTransactionStateException");
        } catch (IllegalTransactionStateException expected) {
            Assert.assertNotNull(expected.getMessage());
        }

        long replayed = new TransactionTemplate(harness.transactionManager).execute(
                status -> harness.publishService.replay(MqType.KAFKA, new Date(1000L), new Date(5000L)));
        Assert.assertEquals(0L, replayed);
        Assert.assertEquals(0, harness.wakeupCount.get());
    }

    /**
     * 场景3：外层事务内 replay 应联动重置主表并批量搬迁历史表，外层回滚时全部变更回滚。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void replayShouldJoinOuterTransactionAndRollbackAtomically() throws Exception {
        TestHarness harness = this.createHarness("replay_outer_tx", false, false);
        Date startTime = new Date(1000L);
        Date endTime = new Date(5000L);
        this.insertRow(harness.jdbc, "TXN_MESSAGE", "act-1", "orig-act-1", 0, MessageStatus.SUCCESS, 2000L, "b1");
        this.insertRow(harness.jdbc, "TXN_MESSAGE_HISTORY", "his-1", "orig-his-1", 0, MessageStatus.SUCCESS, 2500L, "b2");
        this.insertRow(harness.jdbc, "TXN_MESSAGE_HISTORY", "his-2", "orig-his-2", 0, MessageStatus.SUCCESS, 3000L, "b3");
        this.insertRow(harness.jdbc, "TXN_MESSAGE_HISTORY", "dead-1", "orig-dead-1", 1, MessageStatus.DEAD, 3200L, "b4");

        TransactionTemplate txTemplate = new TransactionTemplate(harness.transactionManager);
        txTemplate.execute(status -> {
            long replayed = harness.publishService.replay(MqType.KAFKA, startTime, endTime);
            Assert.assertEquals(3L, replayed);
            Assert.assertEquals(0, harness.wakeupCount.get());
            Assert.assertEquals(Integer.valueOf(MessageStatus.INIT.ordinal()),
                    harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = 'act-1'",
                            Integer.class));
            Assert.assertEquals(Integer.valueOf(1),
                    harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE WHERE id = 'his-1'", Integer.class));
            Assert.assertEquals(Integer.valueOf(1),
                    harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE WHERE id = 'his-2'", Integer.class));
            Assert.assertEquals(Integer.valueOf(0),
                    harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY WHERE id = 'his-1'",
                            Integer.class));
            Assert.assertEquals(Integer.valueOf(0),
                    harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY WHERE id = 'his-2'",
                            Integer.class));
            status.setRollbackOnly();
            return null;
        });

        Assert.assertEquals(0, harness.wakeupCount.get());
        Assert.assertEquals(Integer.valueOf(MessageStatus.SUCCESS.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = 'act-1'",
                        Integer.class));
        Assert.assertEquals(Integer.valueOf(0),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE WHERE id IN ('his-1', 'his-2')",
                        Integer.class));
        Assert.assertEquals(Integer.valueOf(1),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY WHERE id = 'his-1'",
                        Integer.class));
        Assert.assertEquals(Integer.valueOf(1),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY WHERE id = 'his-2'",
                        Integer.class));
        Assert.assertEquals(Integer.valueOf(MessageStatus.DEAD.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE_HISTORY WHERE id = 'dead-1'",
                        Integer.class));

        long committed = txTemplate.execute(status -> harness.publishService.replay(MqType.KAFKA, startTime, endTime));
        Assert.assertEquals(3L, committed);
        Assert.assertEquals(1, harness.wakeupCount.get());
        Assert.assertEquals(Integer.valueOf(MessageStatus.INIT.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = 'act-1'",
                        Integer.class));
        Assert.assertEquals(Integer.valueOf(MessageStatus.INIT.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = 'his-1'",
                        Integer.class));
        Assert.assertEquals(Integer.valueOf(MessageStatus.INIT.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = 'his-2'",
                        Integer.class));
        Assert.assertEquals(Integer.valueOf(1),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY WHERE id = 'dead-1'",
                        Integer.class));
        Assert.assertEquals(Integer.valueOf(0),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY WHERE id IN ('his-1', 'his-2')",
                        Integer.class));
    }

    /**
     * 场景4：批量搬迁遇到 GaussDB 23505 唯一键冲突时，保存点完整回滚并回退逐条搬迁，
     * 冲突记录保留在历史表不丢失，非冲突记录成功搬入主表，外层事务正常提交。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void batchDuplicateKeyShouldRollbackSavepointFallbackToSingleAndKeepOuterTransactionHealthy()
            throws Exception {
        TestHarness harness = this.createHarness("replay_dup_fallback", true, false);
        Date startTime = new Date(1000L);
        Date endTime = new Date(5000L);
        this.insertRow(harness.jdbc, "TXN_MESSAGE", "existing-1", "orig-conflict", 0, MessageStatus.INIT, 100L, "b0");
        this.insertRow(harness.jdbc, "TXN_MESSAGE_HISTORY", "his-1", "orig-conflict", 0, MessageStatus.SUCCESS, 2000L,
                "b1");
        this.insertRow(harness.jdbc, "TXN_MESSAGE_HISTORY", "his-2", "orig-ok", 0, MessageStatus.SUCCESS, 2500L, "b2");

        long replayed = new TransactionTemplate(harness.transactionManager).execute(status -> {
            long count = harness.publishService.replay(MqType.KAFKA, startTime, endTime);
            harness.jdbc.update("INSERT INTO TXN_MESSAGE (id, original_message_id, retry_count, message_status, "
                    + "mq_type, update_time, next_dispatch_time, payload_text, biz_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    "outer-work", "outer-work", 0, MessageStatus.INIT.ordinal(), MqType.KAFKA.ordinal(), 4000L, 4000L,
                    "{}", "b3");
            return count;
        });

        Assert.assertEquals(1L, replayed);
        Assert.assertEquals(1, harness.wakeupCount.get());
        Assert.assertEquals(Integer.valueOf(1),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY WHERE id = 'his-1'",
                        Integer.class));
        Assert.assertEquals(Integer.valueOf(0),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE WHERE id = 'his-1'", Integer.class));
        Assert.assertEquals(Integer.valueOf(0),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY WHERE id = 'his-2'",
                        Integer.class));
        Assert.assertEquals(Integer.valueOf(MessageStatus.INIT.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = 'his-2'",
                        Integer.class));
        Assert.assertEquals(Integer.valueOf(1),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE WHERE id = 'outer-work'", Integer.class));
    }

    /**
     * 场景5：批量删除遇到并发部分抢占抛出 HistoryReplayBatchFallbackException 时，
     * NESTED 保存点应恢复已删除的历史记录，随后回退逐条 NESTED 正常搬迁全部可用记录。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void partialConcurrentClaimShouldRollbackSavepointAndFallbackToSingleWithoutDataLoss() throws Exception {
        TestHarness harness = this.createHarness("replay_partial_claim", false, true);
        Date startTime = new Date(1000L);
        Date endTime = new Date(5000L);
        this.insertRow(harness.jdbc, "TXN_MESSAGE_HISTORY", "his-1", "orig-1", 0, MessageStatus.SUCCESS, 2000L, "b1");
        this.insertRow(harness.jdbc, "TXN_MESSAGE_HISTORY", "his-2", "orig-2", 0, MessageStatus.SUCCESS, 2500L, "b2");

        long replayed = new TransactionTemplate(harness.transactionManager).execute(
                status -> harness.publishService.replay(MqType.KAFKA, startTime, endTime));

        Assert.assertEquals(2L, replayed);
        Assert.assertEquals(1, harness.wakeupCount.get());
        Assert.assertEquals(2, harness.historyCountObservedBeforeSingleFallback.get());
        Assert.assertEquals(Integer.valueOf(0),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY", Integer.class));
        Assert.assertEquals(Integer.valueOf(2),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE WHERE message_status = ?",
                        Integer.class, MessageStatus.INIT.ordinal()));
    }

    /**
     * 场景6：非唯一键完整性异常（SQLState 23502 NOT NULL）必须在 replay 与 archiveSuccessMessage 中
     * 原样抛出并完整回滚外层事务。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void nonUniqueConstraintViolationShouldPropagateAndRollbackOuterTransaction() throws Exception {
        TestHarness replayHarness = this.createHarness("replay_not_null", false, false);
        replayHarness.jdbc.execute("ALTER TABLE TXN_MESSAGE_HISTORY ALTER COLUMN original_message_id VARCHAR(24) NULL");
        this.insertRow(replayHarness.jdbc, "TXN_MESSAGE", "act-1", "orig-act-1", 0, MessageStatus.SUCCESS, 2000L, "b1");
        this.insertRow(replayHarness.jdbc, "TXN_MESSAGE_HISTORY", "his-null-orig", null, 0, MessageStatus.SUCCESS,
                2500L, "b2");

        try {
            new TransactionTemplate(replayHarness.transactionManager).execute(
                    status -> replayHarness.publishService.replay(MqType.KAFKA, new Date(1000L), new Date(5000L)));
            Assert.fail("非唯一键 23502 异常应向上抛出");
        } catch (DataIntegrityViolationException expected) {
            Assert.assertFalse(DuplicateKeyDetector.isDuplicate(expected));
            Assert.assertTrue(this.hasSqlState(expected, "23502"));
        }
        Assert.assertEquals(0, replayHarness.wakeupCount.get());
        Assert.assertEquals(Integer.valueOf(MessageStatus.SUCCESS.ordinal()),
                replayHarness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = 'act-1'",
                        Integer.class));
        Assert.assertEquals(Integer.valueOf(1),
                replayHarness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY WHERE id = 'his-null-orig'",
                        Integer.class));

        TestHarness archiveHarness = this.createHarness("archive_not_null", false, false);
        archiveHarness.jdbc.execute("ALTER TABLE TXN_MESSAGE_HISTORY ALTER COLUMN biz_key VARCHAR(64) NOT NULL");
        this.insertRow(archiveHarness.jdbc, "TXN_MESSAGE", "msg-null-biz", "msg-null-biz", 0, MessageStatus.SUCCESS,
                1000L, null);
        TransactionalMessageRecord archiveRecord = new TransactionalMessageRecord();
        archiveRecord.setId("msg-null-biz");
        archiveRecord.setOriginalMessageId("msg-null-biz");
        archiveRecord.setRetryCount(0);
        archiveRecord.setMqType(MqType.KAFKA);
        archiveRecord.setMessageStatus(MessageStatus.SUCCESS);
        archiveRecord.setUpdateTime(new Date(1000L));
        archiveRecord.setPayloadText("{}");
        archiveRecord.setBizKey(null);

        try {
            new TransactionTemplate(archiveHarness.transactionManager).execute(
                    status -> archiveHarness.repository.archiveSuccessMessage(archiveRecord, new Date(2000L)));
            Assert.fail("归档历史插入遇到 23502 非唯一键异常应向上抛出");
        } catch (DataIntegrityViolationException expected) {
            Assert.assertFalse(DuplicateKeyDetector.isDuplicate(expected));
            Assert.assertTrue(this.hasSqlState(expected, "23502"));
        }
        Assert.assertEquals(Integer.valueOf(MessageStatus.SUCCESS.ordinal()),
                archiveHarness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = 'msg-null-biz'",
                        Integer.class));
        Assert.assertEquals(Integer.valueOf(0),
                archiveHarness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY", Integer.class));
    }

    /**
     * 场景7：archiveSuccessMessage 通过代理的 TxnMqTransactionalService 开启保存点后，
     * 历史表撞 23505 仅回滚保存点，仍能正常删除主表记录并提交外层事务。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void archiveSuccessMessageDuplicateHistoryShouldRollbackSavepointAndDeleteMainMessage() throws Exception {
        TestHarness harness = this.createHarness("archive_dup_savepoint", false, false);
        this.insertRow(harness.jdbc, "TXN_MESSAGE", "msg-1", "msg-1", 0, MessageStatus.SUCCESS, 1000L, "b1");
        this.insertRow(harness.jdbc, "TXN_MESSAGE_HISTORY", "msg-1", "msg-1", 0, MessageStatus.SUCCESS, 1000L, "b1");
        TransactionalMessageRecord record = new TransactionalMessageRecord();
        record.setId("msg-1");
        record.setOriginalMessageId("msg-1");
        record.setRetryCount(0);
        record.setMqType(MqType.KAFKA);
        record.setMessageStatus(MessageStatus.SUCCESS);
        record.setUpdateTime(new Date(1000L));
        record.setPayloadText("{}");
        record.setBizKey("b1");

        int deleted = new TransactionTemplate(harness.transactionManager).execute(
                status -> harness.repository.archiveSuccessMessage(record, new Date(2000L)));

        Assert.assertEquals(1, deleted);
        Assert.assertEquals(Integer.valueOf(0),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE WHERE id = 'msg-1'", Integer.class));
        Assert.assertEquals(Integer.valueOf(1),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY WHERE id = 'msg-1'",
                        Integer.class));
    }

    /**
     * 场景8：跨主表与历史表回放时，历史老消息与主表新消息均保留各自原 update_time 作为 next_dispatch_time，
     * 派发查询按 next_dispatch_time ASC, id ASC 严格还原原始发送顺序。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void replayShouldPreserveOriginalDispatchOrderAcrossHistoryAndMainTable() throws Exception {
        TestHarness harness = this.createHarness("replay_chronological_order", false, false);
        this.insertRow(harness.jdbc, "TXN_MESSAGE_HISTORY", "his-z", "orig-his-z", 0, MessageStatus.SUCCESS, 1000L, "b1");
        this.insertRow(harness.jdbc, "TXN_MESSAGE_HISTORY", "his-a", "orig-his-a", 0, MessageStatus.SUCCESS, 2000L, "b2");
        this.insertRow(harness.jdbc, "TXN_MESSAGE", "act-b", "orig-act-b", 0, MessageStatus.SUCCESS, 3000L, "b3");
        this.insertRow(harness.jdbc, "TXN_MESSAGE", "act-0", "orig-act-0", 0, MessageStatus.SUCCESS, 4000L, "b4");

        long replayBefore = System.currentTimeMillis();
        long replayed = new TransactionTemplate(harness.transactionManager).execute(
                status -> harness.publishService.replay(MqType.KAFKA, new Date(500L), new Date(5000L)));

        Assert.assertEquals(4L, replayed);
        Assert.assertEquals(1, harness.wakeupCount.get());
        List<String> dispatchOrder = harness.jdbc.queryForList(
                "SELECT id FROM TXN_MESSAGE WHERE message_status = ? ORDER BY next_dispatch_time ASC, id ASC",
                String.class, MessageStatus.INIT.ordinal());
        Assert.assertEquals(java.util.Arrays.asList("his-z", "his-a", "act-b", "act-0"), dispatchOrder);
        Assert.assertEquals(Long.valueOf(1000L),
                harness.jdbc.queryForObject("SELECT next_dispatch_time FROM TXN_MESSAGE WHERE id = 'his-z'", Long.class));
        Assert.assertEquals(Long.valueOf(2000L),
                harness.jdbc.queryForObject("SELECT next_dispatch_time FROM TXN_MESSAGE WHERE id = 'his-a'", Long.class));
        Assert.assertEquals(Long.valueOf(3000L),
                harness.jdbc.queryForObject("SELECT next_dispatch_time FROM TXN_MESSAGE WHERE id = 'act-b'", Long.class));
        Assert.assertEquals(Long.valueOf(4000L),
                harness.jdbc.queryForObject("SELECT next_dispatch_time FROM TXN_MESSAGE WHERE id = 'act-0'", Long.class));
        Long refreshedActUpdateTime = harness.jdbc.queryForObject(
                "SELECT update_time FROM TXN_MESSAGE WHERE id = 'act-b'", Long.class);
        Long refreshedHisUpdateTime = harness.jdbc.queryForObject(
                "SELECT update_time FROM TXN_MESSAGE WHERE id = 'his-z'", Long.class);
        Assert.assertNotNull(refreshedActUpdateTime);
        Assert.assertNotNull(refreshedHisUpdateTime);
        Assert.assertTrue(refreshedActUpdateTime.longValue() >= replayBefore);
        Assert.assertTrue(refreshedHisUpdateTime.longValue() >= replayBefore);
    }

    /**
     * 创建基于 H2 内存库和 Spring 事务代理的测试环境。
     *
     * @param dbName                        H2 数据库名称
     * @param skipNotExistsFilterForHistory 是否跳过历史查询的 NOT EXISTS 过滤以模拟并发写冲突窗口
     * @param simulatePartialBatchDelete    是否模拟批量删除历史表仅删除第一条以触发部分抢占回退
     * @return 测试套件实例
     * @throws Exception 反射注入失败
     */
    private TestHarness createHarness(String dbName, boolean skipNotExistsFilterForHistory,
                                      boolean simulatePartialBatchDelete) throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE TXN_MESSAGE ("
                + "id VARCHAR(24) PRIMARY KEY, "
                + "original_message_id VARCHAR(24) NOT NULL, "
                + "retry_count INT NOT NULL, "
                + "message_status INT NOT NULL, "
                + "mq_type INT NOT NULL, "
                + "update_time BIGINT NOT NULL, "
                + "next_dispatch_time BIGINT NULL, "
                + "send_order VARCHAR(44) NOT NULL DEFAULT '0', "
                + "payload_text VARCHAR(255) NOT NULL, "
                + "biz_key VARCHAR(64) NULL, "
                + "CONSTRAINT uk_txn_msg_orig_retry UNIQUE (original_message_id, retry_count))");
        jdbc.execute("CREATE TABLE TXN_MESSAGE_HISTORY ("
                + "id VARCHAR(24) PRIMARY KEY, "
                + "original_message_id VARCHAR(24) NOT NULL, "
                + "retry_count INT NOT NULL, "
                + "message_status INT NOT NULL, "
                + "mq_type INT NOT NULL, "
                + "update_time BIGINT NOT NULL, "
                + "send_order VARCHAR(44) NOT NULL DEFAULT '0', "
                + "payload_text VARCHAR(255) NOT NULL, "
                + "biz_key VARCHAR(64) NULL, "
                + "CONSTRAINT uk_txn_his_orig_retry UNIQUE (original_message_id, retry_count))");

        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        TransactionInterceptor txAdvice = new TransactionInterceptor(transactionManager,
                new AnnotationTransactionAttributeSource());
        ProxyFactory txServiceFactory = new ProxyFactory(new TxnMqTransactionalService());
        txServiceFactory.addAdvice(txAdvice);
        TxnMqTransactionalService proxiedTxService = (TxnMqTransactionalService) txServiceFactory.getProxy();

        AtomicBoolean historyQueriedOnce = new AtomicBoolean(false);
        AtomicInteger historyCountObservedBeforeSingleFallback = new AtomicInteger(-1);
        EzDao dao = this.buildJdbcEzDao(jdbc, skipNotExistsFilterForHistory, historyQueriedOnce,
                simulatePartialBatchDelete, historyCountObservedBeforeSingleFallback);

        EzMybatisTransactionalMessageRepository targetRepo = new EzMybatisTransactionalMessageRepository();
        Field ezDaoField = EzMybatisTransactionalMessageRepository.class.getDeclaredField("ezDao");
        ezDaoField.setAccessible(true);
        ezDaoField.set(targetRepo, dao);
        Field txServiceField = EzMybatisTransactionalMessageRepository.class
                .getDeclaredField("txnMqTransactionalService");
        txServiceField.setAccessible(true);
        txServiceField.set(targetRepo, proxiedTxService);

        ProxyFactory repoProxyFactory = new ProxyFactory(targetRepo);
        repoProxyFactory.addAdvice(txAdvice);
        TransactionalMessageRepository proxiedRepo = (TransactionalMessageRepository) repoProxyFactory.getProxy();

        AtomicInteger wakeupCount = new AtomicInteger(0);
        MessageDispatchWakeupService wakeupService = new MessageDispatchWakeupService() {
            @Override
            public void wakeup() {
                wakeupCount.incrementAndGet();
            }

            @Override
            public void await(long timeoutMillis) {
            }
        };
        MqProducerAdapter kafkaAdapter = new MqProducerAdapter() {
            @Override
            public MqType supportMqType() {
                return MqType.KAFKA;
            }

            @Override
            public void send(DispatchMessage message) {
            }
        };
        MessagePayloadSerializer serializer = new MessagePayloadSerializer() {
            @Override
            public String serialize(Object payload) {
                return payload == null ? "{}" : String.valueOf(payload);
            }

            @Override
            public <T> T deserialize(String payloadText, Type targetType) {
                return null;
            }
        };
        MessagePublishService targetService = new MessagePublishService(
                proxiedRepo,
                serializer,
                wakeupService,
                new MqProducerRouter(Collections.singletonList(kafkaAdapter)));
        ProxyFactory serviceProxyFactory = new ProxyFactory(targetService);
        serviceProxyFactory.addAdvice(txAdvice);
        TransactionalMessageSender proxiedService = (TransactionalMessageSender) serviceProxyFactory.getProxy();
        return new TestHarness(jdbc, transactionManager, proxiedRepo, proxiedService, wakeupCount,
                historyCountObservedBeforeSingleFallback);
    }

    /**
     * 构建将 EzDao 操作路由到 H2 JdbcTemplate 的模拟对象。
     *
     * @param jdbc                                    JdbcTemplate 实例
     * @param skipNotExistsFilterForHistory           是否跳过 NOT EXISTS 过滤以触发批量唯一键冲突
     * @param historyQueriedOnce                      是否已完成首次历史查询标记
     * @param simulatePartialBatchDelete              是否模拟批量删除部分抢占
     * @param historyCountObservedBeforeSingleFallback 逐条回退前观察到的历史表行数
     * @return 模拟的 EzDao
     */
    private EzDao buildJdbcEzDao(JdbcTemplate jdbc, boolean skipNotExistsFilterForHistory,
                                 AtomicBoolean historyQueriedOnce, boolean simulatePartialBatchDelete,
                                 AtomicInteger historyCountObservedBeforeSingleFallback) {
        EzDao dao = Mockito.mock(EzDao.class);
        Mockito.when(dao.query(Mockito.any())).thenAnswer(invocation -> {
            EzQuery<?> query = invocation.getArgument(0);
            if (TransactionalMessageHistoryEntity.class.equals(query.getRetType())) {
                if (skipNotExistsFilterForHistory && !historyQueriedOnce.compareAndSet(false, true)) {
                    return Collections.emptyList();
                }
                String sql = skipNotExistsFilterForHistory
                        ? "SELECT * FROM TXN_MESSAGE_HISTORY WHERE message_status = ? ORDER BY update_time ASC, id ASC"
                        : "SELECT * FROM TXN_MESSAGE_HISTORY h WHERE h.message_status = ? "
                        + "AND NOT EXISTS (SELECT 1 FROM TXN_MESSAGE m WHERE m.id = h.id) "
                        + "AND NOT EXISTS (SELECT 1 FROM TXN_MESSAGE m "
                        + "WHERE m.original_message_id = h.original_message_id AND m.retry_count = h.retry_count) "
                        + "ORDER BY h.update_time ASC, h.id ASC";
                return jdbc.query(sql, (rs, rowNum) -> this.mapHistoryEntity(rs), MessageStatus.SUCCESS.ordinal());
            }
            return jdbc.query("SELECT * FROM TXN_MESSAGE WHERE message_status = ? ORDER BY update_time ASC, id ASC",
                    (rs, rowNum) -> this.mapMessageEntity(rs), MessageStatus.SUCCESS.ordinal());
        });

        Mockito.when(dao.ezUpdate(Mockito.any())).thenAnswer(invocation -> {
            EzUpdate update = invocation.getArgument(0);
            MessageStatus targetStatus = this.extractTargetStatus(update);
            boolean copyUpdateTimeToNextDispatch = this.shouldCopyUpdateTimeToNextDispatch(update);
            Date updateTimeValue = this.extractUpdateTimeArg(update);
            List<String> ids = this.extractIds(update.getWhere().getConditions());
            if (targetStatus == MessageStatus.ARCHIVING) {
                List<Object> whereArgs = this.extractAllWhereArgs(update.getWhere().getConditions());
                Date cleanupBefore = null;
                for (Object argument : whereArgs) {
                    if (argument instanceof Date) {
                        cleanupBefore = (Date) argument;
                    }
                }
                return jdbc.update("UPDATE TXN_MESSAGE SET message_status = ?, update_time = ? "
                                + "WHERE id = ? AND message_status = ? AND update_time <= ?",
                        targetStatus.ordinal(), updateTimeValue.getTime(), ids.get(0),
                        MessageStatus.SUCCESS.ordinal(), cleanupBefore.getTime());
            }
            int updated = 0;
            for (String id : ids) {
                if (copyUpdateTimeToNextDispatch) {
                    updated += jdbc.update("UPDATE TXN_MESSAGE SET message_status = ?, "
                                    + "next_dispatch_time = update_time, update_time = ? "
                                    + "WHERE id = ? AND message_status = ?",
                            targetStatus.ordinal(), updateTimeValue.getTime(), id, MessageStatus.SUCCESS.ordinal());
                } else {
                    updated += jdbc.update("UPDATE TXN_MESSAGE SET message_status = ? "
                                    + "WHERE id = ? AND message_status = ?",
                            targetStatus.ordinal(), id, MessageStatus.SUCCESS.ordinal());
                }
            }
            return updated;
        });

        Mockito.when(dao.ezDelete(Mockito.any())).thenAnswer(invocation -> {
            EzDelete delete = invocation.getArgument(0);
            EntityTable table = (EntityTable) delete.getTable();
            String tableName = TransactionalMessageHistoryEntity.class.equals(table.getEtType())
                    ? "TXN_MESSAGE_HISTORY"
                    : "TXN_MESSAGE";
            List<String> ids = this.extractIds(delete.getWhere().getConditions());
            MessageStatus requiredStatus = this.extractMessageStatus(delete.getWhere().getConditions());
            if (!ids.isEmpty()) {
                if (simulatePartialBatchDelete && ids.size() == 1
                        && historyCountObservedBeforeSingleFallback.get() == -1) {
                    Integer currentCount = jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY",
                            Integer.class);
                    historyCountObservedBeforeSingleFallback.compareAndSet(-1, currentCount == null ? 0 : currentCount);
                }
                int deleted = 0;
                for (String id : ids) {
                    deleted += jdbc.update("DELETE FROM " + tableName
                                    + " WHERE id = ? AND message_status = ?",
                            id, requiredStatus.ordinal());
                    if (simulatePartialBatchDelete && ids.size() > 1 && deleted == 1) {
                        break;
                    }
                }
                return deleted;
            }
            if (simulatePartialBatchDelete && historyCountObservedBeforeSingleFallback.get() == -1) {
                Integer currentCount = jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY", Integer.class);
                historyCountObservedBeforeSingleFallback.compareAndSet(-1, currentCount == null ? 0 : currentCount);
            }
            return jdbc.update("DELETE FROM " + tableName + " WHERE id = ? AND message_status = ?",
                    ids.get(0), requiredStatus.ordinal());
        });

        Mockito.when(dao.insert(Mockito.any())).thenAnswer(invocation -> {
            Object entity = invocation.getArgument(0);
            try {
                if (entity instanceof TransactionalMessageHistoryEntity) {
                    TransactionalMessageHistoryEntity history = (TransactionalMessageHistoryEntity) entity;
                    return jdbc.update("INSERT INTO TXN_MESSAGE_HISTORY (id, original_message_id, retry_count, "
                            + "message_status, mq_type, update_time, send_order, payload_text, biz_key) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            history.getId(), history.getOriginalMessageId(), history.getRetryCount(),
                            history.getMessageStatus().ordinal(), history.getMqType().ordinal(),
                            history.getUpdateTime().getTime(), history.getSendOrder(), history.getPayloadText(),
                            history.getBizKey());
                }
                TransactionalMessageEntity msg = (TransactionalMessageEntity) entity;
                return jdbc.update("INSERT INTO TXN_MESSAGE (id, original_message_id, retry_count, message_status, "
                        + "mq_type, update_time, next_dispatch_time, send_order, payload_text, biz_key) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        msg.getId(), msg.getOriginalMessageId(), msg.getRetryCount(),
                        msg.getMessageStatus().ordinal(), msg.getMqType().ordinal(),
                        msg.getUpdateTime().getTime(),
                        msg.getNextDispatchTime() == null ? null : msg.getNextDispatchTime().getTime(),
                        msg.getSendOrder(), msg.getPayloadText(), msg.getBizKey());
            } catch (DataIntegrityViolationException ex) {
                throw this.translateDuplicateIfUnique(ex);
            }
        });

        Mockito.when(dao.batchInsert(Mockito.any())).thenAnswer(invocation -> {
            Collection<?> entities = invocation.getArgument(0);
            try {
                int inserted = 0;
                for (Object item : entities) {
                    TransactionalMessageEntity msg = (TransactionalMessageEntity) item;
                    inserted += jdbc.update("INSERT INTO TXN_MESSAGE (id, original_message_id, retry_count, "
                            + "message_status, mq_type, update_time, next_dispatch_time, send_order, payload_text, biz_key) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            msg.getId(), msg.getOriginalMessageId(), msg.getRetryCount(),
                            msg.getMessageStatus().ordinal(), msg.getMqType().ordinal(),
                            msg.getUpdateTime().getTime(),
                            msg.getNextDispatchTime() == null ? null : msg.getNextDispatchTime().getTime(),
                            msg.getSendOrder(), msg.getPayloadText(), msg.getBizKey());
                }
                return inserted;
            } catch (DataIntegrityViolationException ex) {
                throw this.translateDuplicateIfUnique(ex);
            }
        });
        return dao;
    }

    /**
     * 仅将真实的唯一键冲突异常包装为 GaussDB 23505，非唯一键异常保持原始 SQLState。
     *
     * @param ex 原始数据完整性异常
     * @return 包装或原始异常
     */
    private RuntimeException translateDuplicateIfUnique(DataIntegrityViolationException ex) {
        if (DuplicateKeyDetector.isDuplicate(ex)) {
            return new DataIntegrityViolationException("GaussDB duplicate", new SQLException("duplicate", "23505"));
        }
        return ex;
    }

    /**
     * 判断异常链中是否包含指定 SQLState。
     *
     * @param throwable 异常对象
     * @param expected  期望 SQLState
     * @return 是否包含
     */
    private boolean hasSqlState(Throwable throwable, String expected) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException) {
                for (SQLException sql = (SQLException) cause; sql != null; sql = sql.getNextException()) {
                    if (expected.equals(sql.getSQLState())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * 插入测试消息行。
     *
     * @param jdbc              JdbcTemplate 实例
     * @param tableName         目标表名
     * @param id                主键
     * @param originalMessageId 原始消息主键
     * @param retryCount        重试次数
     * @param status            消息状态
     * @param updateTimeMillis  更新时间毫秒值
     * @param bizKey            业务键
     */
    private void insertRow(JdbcTemplate jdbc, String tableName, String id, String originalMessageId,
                           int retryCount, MessageStatus status, long updateTimeMillis, String bizKey) {
        if ("TXN_MESSAGE".equals(tableName)) {
            jdbc.update("INSERT INTO TXN_MESSAGE (id, original_message_id, retry_count, message_status, mq_type, "
                    + "update_time, next_dispatch_time, payload_text, biz_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    id, originalMessageId, retryCount, status.ordinal(), MqType.KAFKA.ordinal(),
                    updateTimeMillis, null, "{}", bizKey);
        } else {
            jdbc.update("INSERT INTO TXN_MESSAGE_HISTORY (id, original_message_id, retry_count, message_status, "
                    + "mq_type, update_time, payload_text, biz_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    id, originalMessageId, retryCount, status.ordinal(), MqType.KAFKA.ordinal(),
                    updateTimeMillis, "{}", bizKey);
        }
    }

    /**
     * 映射主表查询结果行。
     *
     * @param rs JDBC 结果集
     * @return 主表实体
     * @throws SQLException 读取列失败
     */
    private TransactionalMessageEntity mapMessageEntity(ResultSet rs) throws SQLException {
        TransactionalMessageEntity entity = new TransactionalMessageEntity();
        entity.setId(rs.getString("id"));
        entity.setOriginalMessageId(rs.getString("original_message_id"));
        entity.setRetryCount(rs.getInt("retry_count"));
        entity.setMessageStatus(MessageStatus.values()[rs.getInt("message_status")]);
        entity.setMqType(MqType.values()[rs.getInt("mq_type")]);
        entity.setUpdateTime(new Date(rs.getLong("update_time")));
        entity.setSendOrder(rs.getString("send_order"));
        entity.setPayloadText(rs.getString("payload_text"));
        entity.setBizKey(rs.getString("biz_key"));
        return entity;
    }

    /**
     * 映射历史表查询结果行。
     *
     * @param rs JDBC 结果集
     * @return 历史表实体
     * @throws SQLException 读取列失败
     */
    private TransactionalMessageHistoryEntity mapHistoryEntity(ResultSet rs) throws SQLException {
        TransactionalMessageHistoryEntity entity = new TransactionalMessageHistoryEntity();
        entity.setId(rs.getString("id"));
        entity.setOriginalMessageId(rs.getString("original_message_id"));
        entity.setRetryCount(rs.getInt("retry_count"));
        entity.setMessageStatus(MessageStatus.values()[rs.getInt("message_status")]);
        entity.setMqType(MqType.values()[rs.getInt("mq_type")]);
        entity.setUpdateTime(new Date(rs.getLong("update_time")));
        entity.setSendOrder(rs.getString("send_order"));
        entity.setPayloadText(rs.getString("payload_text"));
        entity.setBizKey(rs.getString("biz_key"));
        return entity;
    }

    /**
     * 检查更新语句是否将 nextDispatchTime 设为原列 updateTime 且位于 updateTime 赋值之前。
     *
     * @param update 更新对象
     * @return 是否按原更新时间复制为下次派发时间
     */
    private boolean shouldCopyUpdateTimeToNextDispatch(EzUpdate update) {
        int nextDispatchIndex = -1;
        int updateTimeIndex = -1;
        List<UpdateItem> items = update.getSet().getItems();
        for (int index = 0; index < items.size(); index++) {
            UpdateItem item = items.get(index);
            if (!(item instanceof UpdateFieldItem)) {
                continue;
            }
            UpdateFieldItem fieldItem = (UpdateFieldItem) item;
            if (TransactionalMessageEntity.Fields.nextDispatchTime.equals(fieldItem.getField())
                    && fieldItem.getValue() instanceof EntityField
                    && BaseEntity.Fields.updateTime.equals(((EntityField) fieldItem.getValue()).getField())) {
                nextDispatchIndex = index;
            } else if (BaseEntity.Fields.updateTime.equals(fieldItem.getField())) {
                updateTimeIndex = index;
            }
        }
        if (nextDispatchIndex >= 0 && updateTimeIndex >= 0) {
            Assert.assertTrue("nextDispatchTime assignment must precede updateTime assignment",
                    nextDispatchIndex < updateTimeIndex);
            return true;
        }
        return false;
    }

    /**
     * 提取更新语句中 updateTime 的参数值。
     *
     * @param update 更新对象
     * @return 更新时间参数；未设置时返回当前时间
     */
    private Date extractUpdateTimeArg(EzUpdate update) {
        for (UpdateItem item : update.getSet().getItems()) {
            if (item instanceof UpdateFieldItem) {
                UpdateFieldItem fieldItem = (UpdateFieldItem) item;
                if (BaseEntity.Fields.updateTime.equals(fieldItem.getField())
                        && fieldItem.getValue() instanceof ObjArg) {
                    return (Date) ((ObjArg) fieldItem.getValue()).getArg();
                }
            }
        }
        return new Date();
    }

    /**
     * 提取更新语句目标消息状态。
     *
     * @param update 更新对象
     * @return 目标状态
     */
    private MessageStatus extractTargetStatus(EzUpdate update) {
        for (UpdateItem item : update.getSet().getItems()) {
            if (item instanceof UpdateFieldItem) {
                UpdateFieldItem fieldItem = (UpdateFieldItem) item;
                if (TransactionalMessageEntity.Fields.messageStatus.equals(fieldItem.getField())) {
                    return (MessageStatus) ((ObjArg) fieldItem.getValue()).getArg();
                }
            }
        }
        throw new IllegalStateException("messageStatus not found in update");
    }

    /**
     * 提取 ID 等值或 IN 条件中的主键值。
     *
     * @param conditions WHERE 条件集合
     * @return 主键列表
     */
    private List<String> extractIds(List<?> conditions) {
        List<String> ids = new ArrayList<>();
        for (Object condition : conditions) {
            if (!(condition instanceof ArgCompareArgCondition)) {
                continue;
            }
            ArgCompareArgCondition comparison = (ArgCompareArgCondition) condition;
            if (!(comparison.getLeftValue() instanceof EntityField)
                    || !BaseEntity.Fields.id.equals(((EntityField) comparison.getLeftValue()).getField())) {
                continue;
            }
            if (comparison.getOperator() == Operator.in) {
                for (Operand operand : comparison.getRightValues()) {
                    if (operand instanceof ObjArg) {
                        ids.add(String.valueOf(((ObjArg) operand).getArg()));
                    }
                }
            } else if (comparison.getRightValue() instanceof ObjArg) {
                ids.add(String.valueOf(((ObjArg) comparison.getRightValue()).getArg()));
            }
        }
        return ids;
    }

    /**
     * 提取顶层状态条件的状态值。
     *
     * @param conditions WHERE 条件集合
     * @return SQL 条件中的状态
     */
    private MessageStatus extractMessageStatus(List<?> conditions) {
        for (Object item : conditions) {
            if (!(item instanceof ArgCompareArgCondition)) {
                continue;
            }
            ArgCompareArgCondition comparison = (ArgCompareArgCondition) item;
            EntityField entityField;
            Operand valueOperand;
            if (comparison.getLeftValue() instanceof EntityField) {
                entityField = (EntityField) comparison.getLeftValue();
                valueOperand = comparison.getRightValue();
            } else if (comparison.getRightValue() instanceof EntityField) {
                entityField = (EntityField) comparison.getRightValue();
                valueOperand = comparison.getLeftValue();
            } else {
                continue;
            }
            if (!TransactionalMessageEntity.Fields.messageStatus.equals(entityField.getField())
                    || !(valueOperand instanceof ObjArg)) {
                continue;
            }
            Object value = ((ObjArg) valueOperand).getArg();
            if (value instanceof MessageStatus) {
                return (MessageStatus) value;
            }
            if (value instanceof Number) {
                return MessageStatus.values()[((Number) value).intValue()];
            }
        }
        throw new IllegalStateException("messageStatus condition not found");
    }

    /**
     * 提取 WHERE 条件中的全部参数值。
     *
     * @param conditions 条件集合
     * @return 参数值列表
     */
    private List<Object> extractAllWhereArgs(List<?> conditions) {
        List<Object> values = new ArrayList<>();
        for (Object condition : conditions) {
            if (condition instanceof ArgCompareArgCondition) {
                ArgCompareArgCondition cmp = (ArgCompareArgCondition) condition;
                Operand rightValue = cmp.getRightValue();
                if (rightValue instanceof ObjArg) {
                    values.add(((ObjArg) rightValue).getArg());
                } else if (cmp.getRightValues() != null && !cmp.getRightValues().isEmpty()) {
                    List<Object> listArgs = new ArrayList<>();
                    for (Operand operand : cmp.getRightValues()) {
                        listArgs.add(((ObjArg) operand).getArg());
                    }
                    values.add(listArgs);
                }
            }
        }
        return values;
    }

    /**
     * 测试上下文套件。
     */
    private static final class TestHarness {
        /**
         * JDBC 模板
         */
        private final JdbcTemplate jdbc;
        /**
         * 事务管理器
         */
        private final DataSourceTransactionManager transactionManager;
        /**
         * 带事务代理的仓储
         */
        private final TransactionalMessageRepository repository;
        /**
         * 带事务代理的发布服务
         */
        private final TransactionalMessageSender publishService;
        /**
         * 派发唤醒计数
         */
        private final AtomicInteger wakeupCount;
        /**
         * 逐条回退前观察到的历史表记录数
         */
        private final AtomicInteger historyCountObservedBeforeSingleFallback;

        /**
         * 构造测试上下文套件。
         *
         * @param jdbc                                    JDBC 模板
         * @param transactionManager                      事务管理器
         * @param repository                              带事务代理的仓储
         * @param publishService                          带事务代理的发布服务
         * @param wakeupCount                             派发唤醒计数
         * @param historyCountObservedBeforeSingleFallback 逐条回退前观察到的历史表记录数
         */
        private TestHarness(JdbcTemplate jdbc, DataSourceTransactionManager transactionManager,
                            TransactionalMessageRepository repository, TransactionalMessageSender publishService,
                            AtomicInteger wakeupCount, AtomicInteger historyCountObservedBeforeSingleFallback) {
            this.jdbc = jdbc;
            this.transactionManager = transactionManager;
            this.repository = repository;
            this.publishService = publishService;
            this.wakeupCount = wakeupCount;
            this.historyCountObservedBeforeSingleFallback = historyCountObservedBeforeSingleFallback;
        }
    }
}
