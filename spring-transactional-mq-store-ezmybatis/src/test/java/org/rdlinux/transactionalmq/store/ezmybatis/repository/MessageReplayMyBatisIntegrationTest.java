package org.rdlinux.transactionalmq.store.ezmybatis.repository;

import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.rdlinux.ezmybatis.EzMybatisConfig;
import org.rdlinux.ezmybatis.constant.DbType;
import org.rdlinux.ezmybatis.core.EzMybatisContent;
import org.rdlinux.ezmybatis.core.dao.EzDao;
import org.rdlinux.ezmybatis.core.mapper.EzMapper;
import org.rdlinux.transactionalmq.api.model.MessageReplayRequest;
import org.rdlinux.transactionalmq.api.producer.TransactionalMessageSender;
import org.rdlinux.transactionalmq.common.enums.MessageStatus;
import org.rdlinux.transactionalmq.common.enums.MqType;
import org.rdlinux.transactionalmq.core.model.DispatchMessage;
import org.rdlinux.transactionalmq.core.model.TransactionalMessageRecord;
import org.rdlinux.transactionalmq.core.mq.MqProducerAdapter;
import org.rdlinux.transactionalmq.core.mq.MqProducerRouter;
import org.rdlinux.transactionalmq.core.repository.TransactionalMessageRepository;
import org.rdlinux.transactionalmq.core.service.MessageDispatchService;
import org.rdlinux.transactionalmq.core.service.MessagePublishService;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.support.TransactionTemplate;

import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.lang.reflect.Field;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 使用真实 MyBatis Mapper 与 H2 验证回放查询、版本保护及派发顺序。
 */
public class MessageReplayMyBatisIntegrationTest {

    /**
     * 当前测试创建的 ez-mybatis 配置，用于测试结束后的清理。
     */
    private final List<Configuration> configurations = new ArrayList<>();

    /**
     * 清除 ez-mybatis 全局配置缓存。
     */
    @After
    public void clearMyBatisConfigurations() {
        for (Configuration configuration : this.configurations) {
            EzMybatisContent.destroy(configuration);
        }
        this.configurations.clear();
    }

    /**
     * 验证候选预查询命中 MyBatis 本地缓存后，仍可在同一事务中完成回放更新。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void replayAfterCachedCandidateQueryShouldCompleteWithinSameTransaction() throws Exception {
        TestHarness harness = this.createHarness("replay_mapper_cache");
        TransactionalMessageRecord record = this.buildRecord("cache-1", MessageStatus.SUCCESS, 2000L, "cache-key");
        this.saveRecord(harness, record);
        MessageReplayRequest request = this.buildRequest(new Date(0L), new Date(5000L));

        Long replayed = new TransactionTemplate(harness.transactionManager).execute(status -> {
            List<TransactionalMessageRecord> candidates = harness.repository.findReplayCandidates(
                    request, null, null, 500);
            Assert.assertEquals(1, candidates.size());
            Assert.assertEquals("cache-1", candidates.get(0).getId());
            return harness.publishService.replay(request.setIncludeHistory(false));
        });

        Assert.assertEquals(Long.valueOf(1L), replayed);
        Assert.assertEquals(Integer.valueOf(MessageStatus.INIT.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = ?",
                        Integer.class, "cache-1"));
    }

    /**
     * 验证一次成功派发后回放时，即使数据库将发送时间折叠到同一秒，也保留实际派发顺序。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void replayShouldPreserveActualDispatchOrderWhenDatabaseTimestampsTie() throws Exception {
        TestHarness harness = this.createHarness("replay_mapper_order");
        this.saveRecord(harness, this.buildRecord("z-first", MessageStatus.INIT, 1000L, "order-1"));
        this.saveRecord(harness, this.buildRecord("a-second", MessageStatus.INIT, 2000L, "order-2"));

        int firstDispatchCount = harness.dispatchService.dispatchPendingMessages(10);
        List<String> firstDispatchOrder = new ArrayList<>(harness.sentMessageIds);
        Assert.assertEquals(2, firstDispatchCount);
        Assert.assertEquals(Arrays.asList("z-first", "a-second"), firstDispatchOrder);

        String firstOrderKey = this.readSendOrder(harness, "z-first");
        String secondOrderKey = this.readSendOrder(harness, "a-second");
        Assert.assertNotNull(firstOrderKey);
        Assert.assertNotNull(secondOrderKey);
        Assert.assertTrue(firstOrderKey.compareTo(secondOrderKey) < 0);

        Timestamp tiedTimestamp = Timestamp.valueOf("2026-01-01 00:00:00");
        harness.jdbc.update("UPDATE TXN_MESSAGE SET update_time = ? WHERE id IN (?, ?)",
                tiedTimestamp, "z-first", "a-second");
        Assert.assertEquals(tiedTimestamp,
                harness.jdbc.queryForObject("SELECT update_time FROM TXN_MESSAGE WHERE id = ?",
                        Timestamp.class, "z-first"));
        Assert.assertEquals(tiedTimestamp,
                harness.jdbc.queryForObject("SELECT update_time FROM TXN_MESSAGE WHERE id = ?",
                        Timestamp.class, "a-second"));

        MessageReplayRequest request = this.buildRequest(new Date(0L), new Date(System.currentTimeMillis() + 10000L))
                .setIncludeHistory(false);
        Long replayed = new TransactionTemplate(harness.transactionManager).execute(
                status -> harness.publishService.replay(request));
        Assert.assertEquals(Long.valueOf(2L), replayed);

        harness.sentMessageIds.clear();
        int replayDispatchCount = harness.dispatchService.dispatchPendingMessages(10);
        Assert.assertEquals(2, replayDispatchCount);
        Assert.assertEquals(firstDispatchOrder, harness.sentMessageIds);
    }

    /**
     * 验证主表候选读取后更新时间发生变化时，按 ID 和 SUCCESS 状态仍可回放。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void replayShouldResetMainCandidateByIdAfterUpdateTimeChanged() throws Exception {
        TestHarness harness = this.createHarness("replay_mapper_stale");
        TransactionalMessageRecord record = this.buildRecord("stale-1", MessageStatus.SUCCESS, 2000L, "stale-key");
        this.saveRecord(harness, record);
        Timestamp changedTimestamp = Timestamp.valueOf("2026-01-01 00:00:04");
        AtomicBoolean changedOnce = new AtomicBoolean(false);
        TransactionalMessageRepository racingRepository = this.wrapRepository(harness.repository,
                "findReplayCandidates", () -> {
                    if (changedOnce.compareAndSet(false, true)) {
                        harness.jdbc.update("UPDATE TXN_MESSAGE SET update_time = ?, send_order = ? WHERE id = ?",
                                changedTimestamp, "newer-order", "stale-1");
                    }
                });
        TransactionalMessageSender racingPublishService = this.createPublishService(
                racingRepository, harness.transactionManager);

        Long replayed = new TransactionTemplate(harness.transactionManager).execute(status ->
                racingPublishService.replay(this.buildRequest(new Date(0L), new Date(5000L))
                        .setIncludeHistory(false)));

        Assert.assertEquals(Long.valueOf(1L), replayed);
        Assert.assertEquals(Integer.valueOf(MessageStatus.INIT.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = ?",
                        Integer.class, "stale-1"));
        Assert.assertEquals(changedTimestamp,
                harness.jdbc.queryForObject("SELECT next_dispatch_time FROM TXN_MESSAGE WHERE id = ?",
                        Timestamp.class, "stale-1"));
    }

    /**
     * 验证历史表候选读取后仍按 ID 和 SUCCESS 状态回迁记录。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void replayShouldRestoreHistoryCandidateByIdAfterVersionChanged() throws Exception {
        TestHarness harness = this.createHarness("replay_mapper_stale_history");
        Timestamp originalTimestamp = Timestamp.valueOf("2026-01-01 00:00:02");
        Timestamp changedTimestamp = Timestamp.valueOf("2026-01-01 00:00:04");
        this.insertHistoryRecord(harness.jdbc, "stale-history", originalTimestamp);
        AtomicBoolean changedOnce = new AtomicBoolean(false);
        TransactionalMessageRepository racingRepository = this.wrapRepository(harness.repository,
                "findHistoryReplayCandidates", () -> {
                    if (changedOnce.compareAndSet(false, true)) {
                        harness.jdbc.update("UPDATE TXN_MESSAGE_HISTORY SET update_time = ?, send_order = ? "
                                        + "WHERE id = ?",
                                changedTimestamp, "newer-history-order", "stale-history");
                    }
                });
        TransactionalMessageSender racingPublishService = this.createPublishService(
                racingRepository, harness.transactionManager);

        Long replayed = new TransactionTemplate(harness.transactionManager).execute(status ->
                racingPublishService.replay(this.buildRequest(
                        new Date(originalTimestamp.getTime() - 1000L),
                        new Date(changedTimestamp.getTime() + 1000L))));

        Assert.assertEquals(Long.valueOf(1L), replayed);
        Assert.assertEquals(Integer.valueOf(0),
                harness.jdbc.queryForObject("SELECT COUNT(*) FROM TXN_MESSAGE_HISTORY WHERE id = ?",
                        Integer.class, "stale-history"));
        Assert.assertEquals(Integer.valueOf(MessageStatus.INIT.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = ?",
                        Integer.class, "stale-history"));
        Assert.assertEquals(originalTimestamp,
                harness.jdbc.queryForObject("SELECT next_dispatch_time FROM TXN_MESSAGE WHERE id = ?",
                        Timestamp.class, "stale-history"));
    }

    /**
     * 验证单空格 Kafka key 作为回放条件时，不会被规范化成未设置过滤条件。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void replayShouldMatchWhitespaceKafkaKeyExactly() throws Exception {
        TestHarness harness = this.createHarness("replay_mapper_kafka_key");
        this.saveRecord(harness, this.buildRecord("blank-key", MessageStatus.SUCCESS, 2000L, " "));
        this.saveRecord(harness, this.buildRecord("normal-key", MessageStatus.SUCCESS, 3000L, "order-key"));

        MessageReplayRequest request = this.buildRequest(new Date(0L), new Date(5000L))
                .setRoute(" ")
                .setIncludeHistory(false);
        Long replayed = new TransactionTemplate(harness.transactionManager).execute(
                status -> harness.publishService.replay(request));

        Assert.assertEquals(Long.valueOf(1L), replayed);
        Assert.assertEquals(Integer.valueOf(MessageStatus.INIT.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = ?",
                        Integer.class, "blank-key"));
        Assert.assertEquals(Integer.valueOf(MessageStatus.SUCCESS.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = ?",
                        Integer.class, "normal-key"));
    }

    /**
     * 验证不区分大小写的数据库仍能区分大小写不同的 Kafka topic 和 key。
     *
     * @throws Exception 初始化测试环境失败
     */
    @Test
    public void replayShouldMatchKafkaTopicAndKeyExactlyWhenDatabaseCollationIgnoresCase() throws Exception {
        TestHarness harness = this.createHarness("replay_mapper_kafka_case");
        this.saveRecord(harness, this.buildRecord("case-upper", MessageStatus.SUCCESS, 2000L, "Order-Key"));
        this.saveRecord(harness, this.buildRecord("case-lower", MessageStatus.SUCCESS, 3000L, "order-key"));
        TransactionalMessageRecord otherTopic = this.buildRecord("other-topic", MessageStatus.SUCCESS,
                3500L, "order-key");
        otherTopic.setDestination("Integration-test-topic");
        this.saveRecord(harness, otherTopic);

        MessageReplayRequest request = this.buildRequest(new Date(0L), new Date(5000L))
                .setDestination("integration-test-topic")
                .setRoute("order-key")
                .setIncludeHistory(false);
        Long replayed = new TransactionTemplate(harness.transactionManager).execute(
                status -> harness.publishService.replay(request));

        Assert.assertEquals(Long.valueOf(1L), replayed);
        Assert.assertEquals(Integer.valueOf(MessageStatus.SUCCESS.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = ?",
                        Integer.class, "case-upper"));
        Assert.assertEquals(Integer.valueOf(MessageStatus.INIT.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = ?",
                        Integer.class, "case-lower"));
        Assert.assertEquals(Integer.valueOf(MessageStatus.SUCCESS.ordinal()),
                harness.jdbc.queryForObject("SELECT message_status FROM TXN_MESSAGE WHERE id = ?",
                        Integer.class, "other-topic"));
    }

    /**
     * 创建包含真实 ez-mybatis Mapper 的测试环境。
     *
     * @param databaseName H2 数据库名称
     * @return 测试环境
     * @throws Exception 初始化测试环境失败
     */
    private TestHarness createHarness(String databaseName) throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + databaseName
                        + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;CASE_INSENSITIVE_IDENTIFIERS=TRUE;IGNORECASE=TRUE",
                "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        this.createSchema(jdbc);

        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        Configuration configuration = new Configuration(new Environment("test",
                new SpringManagedTransactionFactory(), dataSource));
        EzMybatisConfig ezMybatisConfig = new EzMybatisConfig(configuration);
        ezMybatisConfig.setDbType(DbType.POSTGRE_SQL);
        EzMybatisContent.init(ezMybatisConfig);
        this.configurations.add(configuration);

        SqlSessionTemplate sqlSession = new SqlSessionTemplate(new SqlSessionFactoryBuilder().build(configuration));
        EzMybatisTransactionalMessageRepository targetRepository = new EzMybatisTransactionalMessageRepository();
        Field daoField = EzMybatisTransactionalMessageRepository.class.getDeclaredField("ezDao");
        daoField.setAccessible(true);
        daoField.set(targetRepository, new EzDao(sqlSession.getMapper(EzMapper.class)));

        TransactionInterceptor transactionAdvice = new TransactionInterceptor(transactionManager,
                new AnnotationTransactionAttributeSource());
        ProxyFactory repositoryFactory = new ProxyFactory(targetRepository);
        repositoryFactory.addAdvice(transactionAdvice);
        TransactionalMessageRepository repository = (TransactionalMessageRepository) repositoryFactory.getProxy();

        List<String> sentMessageIds = new ArrayList<>();
        MqProducerAdapter adapter = new MqProducerAdapter() {
            @Override
            public MqType supportMqType() {
                return MqType.KAFKA;
            }

            @Override
            public void send(DispatchMessage message) {
                sentMessageIds.add(message.getId());
            }
        };
        MqProducerRouter router = new MqProducerRouter(Collections.singletonList(adapter));
        MessageDispatchService dispatchService = new MessageDispatchService(repository, router);
        MessagePublishService targetPublishService = new MessagePublishService(repository, null, null, router);
        ProxyFactory publishServiceFactory = new ProxyFactory(targetPublishService);
        publishServiceFactory.addAdvice(transactionAdvice);
        TransactionalMessageSender publishService = (TransactionalMessageSender) publishServiceFactory.getProxy();
        return new TestHarness(jdbc, transactionManager, repository, publishService, dispatchService,
                sentMessageIds);
    }

    /**
     * 创建回放测试所需的主表和历史表。
     *
     * @param jdbc JDBC 模板
     */
    private void createSchema(JdbcTemplate jdbc) {
        String messageColumns = "id VARCHAR(24) PRIMARY KEY, "
                + "create_time TIMESTAMP(0) NOT NULL, update_time TIMESTAMP(0) NOT NULL, "
                + "message_key VARCHAR(128) NOT NULL, producer_code VARCHAR(64) NOT NULL, "
                + "mq_type INTEGER NOT NULL, destination VARCHAR(256) NOT NULL, route VARCHAR(256), "
                + "sharding_key VARCHAR(128), payload_text CLOB NOT NULL, headers_json CLOB NOT NULL, "
                + "biz_key VARCHAR(128), message_status INTEGER NOT NULL, next_dispatch_time TIMESTAMP(0), "
                + "send_order VARCHAR(44) NOT NULL DEFAULT '0', original_message_id VARCHAR(24) NOT NULL, "
                + "retry_count INTEGER NOT NULL DEFAULT 0, consumer_code VARCHAR(64), last_error VARCHAR(2000), "
                + "parent_id VARCHAR(24), root_id VARCHAR(24), dispatch_owner VARCHAR(128), "
                + "dispatch_token VARCHAR(24), dispatch_expire_time TIMESTAMP(0), ";
        jdbc.execute("CREATE TABLE TXN_MESSAGE (" + messageColumns
                + "CONSTRAINT uk_txn_message_original_retry UNIQUE (original_message_id, retry_count))");
        jdbc.execute("CREATE TABLE TXN_MESSAGE_HISTORY (" + messageColumns
                + "CONSTRAINT uk_txn_history_original_retry UNIQUE (original_message_id, retry_count))");
    }

    /**
     * 创建并保存事务消息记录。
     *
     * @param harness 测试环境
     * @param record 待保存的消息记录
     */
    private void saveRecord(TestHarness harness, TransactionalMessageRecord record) {
        new TransactionTemplate(harness.transactionManager).execute(status -> harness.repository.save(record));
    }

    /**
     * 创建事务消息记录。
     *
     * @param id 消息 id
     * @param status 消息状态
     * @param nextDispatchTime 下次派发时间
     * @param route Kafka key 或消息路由
     * @return 消息记录
     */
    private TransactionalMessageRecord buildRecord(String id, MessageStatus status, long nextDispatchTime,
                                                   String route) {
        TransactionalMessageRecord record = new TransactionalMessageRecord();
        record.setId(id);
        record.setOriginalMessageId(id);
        record.setRetryCount(0);
        record.setMessageKey("key-" + id);
        record.setProducerCode("integration-test");
        record.setMqType(MqType.KAFKA);
        record.setDestination("integration-test-topic");
        record.setRoute(route);
        record.setPayloadText("payload-" + id);
        record.setMessageStatus(status);
        record.setCreateTime(new Date(nextDispatchTime));
        record.setUpdateTime(new Date(nextDispatchTime));
        record.setNextDispatchTime(new Date(nextDispatchTime));
        return record;
    }

    /**
     * 创建基础回放请求。
     *
     * @param startTime 起始时间
     * @param endTime 截止时间
     * @return 回放请求
     */
    private MessageReplayRequest buildRequest(Date startTime, Date endTime) {
        return new MessageReplayRequest().setMqType(MqType.KAFKA).setStartTime(startTime).setEndTime(endTime);
    }

    /**
     * 创建可在候选读取后修改消息记录的仓储代理。
     *
     * @param targetRepository 原始仓储代理
     * @param afterCandidateRead 候选读取后的并发更新
     * @return 带并发修改回调的仓储代理
     */
    private TransactionalMessageRepository wrapRepository(TransactionalMessageRepository targetRepository,
                                                           String interceptedMethod,
                                                           Runnable afterCandidateRead) {
        ProxyFactory repositoryFactory = new ProxyFactory(targetRepository);
        repositoryFactory.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation -> {
            Object result = invocation.proceed();
            if (interceptedMethod.equals(invocation.getMethod().getName())) {
                afterCandidateRead.run();
            }
            return result;
        });
        return (TransactionalMessageRepository) repositoryFactory.getProxy();
    }

    /**
     * 创建使用指定仓储代理的发布服务。
     *
     * @param repository 仓储代理
     * @return 带事务代理的发布服务
     */
    private TransactionalMessageSender createPublishService(TransactionalMessageRepository repository,
                                                            DataSourceTransactionManager transactionManager) {
        MessagePublishService targetPublishService = new MessagePublishService(repository, null, null,
                this.createRouter());
        ProxyFactory publishServiceFactory = new ProxyFactory(targetPublishService);
        publishServiceFactory.addAdvice(new TransactionInterceptor(transactionManager,
                new AnnotationTransactionAttributeSource()));
        publishServiceFactory.setInterfaces(TransactionalMessageSender.class);
        return (TransactionalMessageSender) publishServiceFactory.getProxy();
    }

    /**
     * 创建用于校验回放 MQ 类型的 Kafka 路由器。
     *
     * @return Kafka 路由器
     */
    private MqProducerRouter createRouter() {
        MqProducerAdapter adapter = new MqProducerAdapter() {
            @Override
            public MqType supportMqType() {
                return MqType.KAFKA;
            }

            @Override
            public void send(DispatchMessage message) {
            }
        };
        return new MqProducerRouter(Collections.singletonList(adapter));
    }

    /**
     * 插入一条用于历史消息回放测试的成功记录。
     *
     * @param jdbc JDBC 模板
     * @param messageId 消息 id
     * @param updateTime 历史发送时间
     */
    private void insertHistoryRecord(JdbcTemplate jdbc, String messageId, Timestamp updateTime) {
        jdbc.update("INSERT INTO TXN_MESSAGE_HISTORY (id, create_time, update_time, message_key, producer_code, "
                        + "mq_type, destination, route, payload_text, headers_json, message_status, send_order, "
                        + "original_message_id, retry_count) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                messageId, updateTime, updateTime, "key-" + messageId, "integration-test", MqType.KAFKA.ordinal(),
                "integration-test-topic", "history-key", "payload-" + messageId, "{}", MessageStatus.SUCCESS.ordinal(),
                "old-order", messageId, 0);
    }

    /**
     * 查询指定消息的成功投递顺序值。
     *
     * @param harness 测试环境
     * @param messageId 消息 id
     * @return 成功投递顺序值
     */
    private String readSendOrder(TestHarness harness, String messageId) {
        return harness.jdbc.queryForObject("SELECT send_order FROM TXN_MESSAGE WHERE id = ?", String.class, messageId);
    }

    /**
     * 测试上下文。
     */
    private static final class TestHarness {
        /**
         * JDBC 模板。
         */
        private final JdbcTemplate jdbc;
        /**
         * 数据源事务管理器。
         */
        private final DataSourceTransactionManager transactionManager;
        /**
         * 带真实 Mapper 的事务消息仓储代理。
         */
        private final TransactionalMessageRepository repository;
        /**
         * 带事务代理的发布服务。
         */
        private final TransactionalMessageSender publishService;
        /**
         * 使用真实仓储的派发服务。
         */
        private final MessageDispatchService dispatchService;
        /**
         * 捕获 MQ 实际发送顺序的消息 id 列表。
         */
        private final List<String> sentMessageIds;

        private TestHarness(JdbcTemplate jdbc, DataSourceTransactionManager transactionManager,
                            TransactionalMessageRepository repository, TransactionalMessageSender publishService,
                            MessageDispatchService dispatchService, List<String> sentMessageIds) {
            this.jdbc = jdbc;
            this.transactionManager = transactionManager;
            this.repository = repository;
            this.publishService = publishService;
            this.dispatchService = dispatchService;
            this.sentMessageIds = sentMessageIds;
        }
    }
}
