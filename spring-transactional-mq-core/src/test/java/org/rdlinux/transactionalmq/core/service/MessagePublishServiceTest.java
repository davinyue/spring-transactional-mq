package org.rdlinux.transactionalmq.core.service;

import org.junit.Assert;
import org.junit.Test;
import org.rdlinux.transactionalmq.api.model.ConsumeContext;
import org.rdlinux.transactionalmq.api.model.MessageReplayRequest;
import org.rdlinux.transactionalmq.api.model.TransactionalMessage;
import org.rdlinux.transactionalmq.api.serialize.MessagePayloadSerializer;
import org.rdlinux.transactionalmq.common.enums.MqType;
import org.rdlinux.transactionalmq.core.mq.MqProducerAdapter;
import org.rdlinux.transactionalmq.core.mq.MqProducerRouter;
import org.rdlinux.transactionalmq.core.model.TransactionalMessageRecord;
import org.rdlinux.transactionalmq.core.repository.HistoryReplayBatchFallbackException;
import org.rdlinux.transactionalmq.core.repository.TransactionalMessageRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.sql.BatchUpdateException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 消息发布服务测试
 */
public class MessagePublishServiceTest {
    @Test
    public void publishShouldSaveRecordAndReturnAcceptedResult() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        MessagePayloadSerializer serializer = new MessagePayloadSerializer() {
            @Override
            public String serialize(Object payload) {
                return "serialized-" + payload;
            }

            @Override
            public <T> T deserialize(String payloadText, Type targetType) {
                return null;
            }
        };
        MessagePublishService service = new MessagePublishService(repository, serializer, null,
                this.buildRouter(MqType.RABBITMQ));

        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setId("msg-1")
                .setMessageKey("message-key-1")
                .setProducerCode("producer-1")
                .setDestination("demo.exchange")
                .setRoute("demo.route")
                .setShardingKey("order-1")
                .setPayload("payload-value")
                .setBizKey("biz-1");

        String messageId = service.send(MqType.RABBITMQ, message);

        Assert.assertNotNull(messageId);
        Assert.assertNotNull(repository.savedRecord);
        Assert.assertEquals(messageId, repository.savedRecord.getId());
        Assert.assertEquals(messageId, repository.savedRecord.getRootId());
        Assert.assertEquals(messageId, repository.savedRecord.getOriginalMessageId());
        Assert.assertEquals(Integer.valueOf(0), repository.savedRecord.getRetryCount());
        Assert.assertNull(repository.savedRecord.getParentId());
        Assert.assertEquals("serialized-payload-value", repository.savedRecord.getPayloadText());
        Assert.assertEquals("producer-1", repository.savedRecord.getProducerCode());
        Assert.assertEquals("demo.exchange", repository.savedRecord.getDestination());
        Assert.assertEquals("demo.route", repository.savedRecord.getRoute());
        Assert.assertEquals("order-1", repository.savedRecord.getShardingKey());
    }

    /**
     * 验证延迟发送会保存最早派发时间并返回消息 id。
     */
    @Test
    public void sendAfterShouldSaveNextDispatchTimeAndReturnMessageId() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(), null,
                this.buildRouter(MqType.RABBITMQ));
        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setMessageKey("message-key-delay")
                .setPayload("payload-delay");
        Duration delay = Duration.ofSeconds(5L);
        long requestTimeMillis = System.currentTimeMillis();

        String messageId = service.sendAfter(MqType.RABBITMQ, message, delay);

        long completionTimeMillis = System.currentTimeMillis();
        Assert.assertNotNull(messageId);
        Assert.assertEquals(messageId, repository.savedRecord.getId());
        Assert.assertTrue(repository.savedRecord.getNextDispatchTime().getTime()
                >= requestTimeMillis + delay.toMillis());
        Assert.assertTrue(repository.savedRecord.getNextDispatchTime().getTime()
                <= completionTimeMillis + delay.toMillis());
    }

    /**
     * 验证延迟发送会拒绝无效、精度不足和超出可表示范围的延迟。
     */
    @Test
    public void sendAfterShouldRejectInvalidDelayBeforeSaving() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(), null,
                this.buildRouter(MqType.RABBITMQ));
        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setMessageKey("message-key-invalid-delay")
                .setPayload("payload-invalid-delay");
        Duration[] invalidDelays = new Duration[]{null, Duration.ZERO, Duration.ofMillis(-1L),
                Duration.ofNanos(1L), Duration.ofSeconds(Long.MAX_VALUE)};

        for (Duration delay : invalidDelays) {
            try {
                service.sendAfter(MqType.RABBITMQ, message, delay);
                Assert.fail("expected IllegalArgumentException for delay: " + delay);
            } catch (IllegalArgumentException expected) {
                Assert.assertNull(repository.savedRecord);
            }
        }
    }

    /**
     * 验证带父消息的延迟发送会保存链路标识和最早派发时间。
     */
    @Test
    public void sendWithParentAfterShouldSaveParentChainAndNextDispatchTime() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(), null,
                this.buildRouter(MqType.RABBITMQ));
        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setMessageKey("message-key-parent-delay")
                .setPayload("payload-parent-delay");
        ConsumeContext parentContext = new ConsumeContext()
                .setId("parent-delay-1")
                .setRootId("root-delay-1");
        Duration delay = Duration.ofSeconds(4L);
        long requestTimeMillis = System.currentTimeMillis();

        String messageId = service.sendWithParentAfter(MqType.RABBITMQ, message, parentContext, delay);

        long completionTimeMillis = System.currentTimeMillis();
        Assert.assertEquals("parent-delay-1", repository.savedRecord.getParentId());
        Assert.assertEquals("root-delay-1", repository.savedRecord.getRootId());
        Assert.assertEquals(messageId, repository.savedRecord.getId());
        Assert.assertTrue(repository.savedRecord.getNextDispatchTime().getTime()
                >= requestTimeMillis + delay.toMillis());
        Assert.assertTrue(repository.savedRecord.getNextDispatchTime().getTime()
                <= completionTimeMillis + delay.toMillis());
    }

    @Test
    public void transactionalMessageRecordFromShouldNotGenerateSeparateMessageIdentifier() {
        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setId("api-id")
                .setMessageKey("message-key-2")
                .setProducerCode("producer-2")
                .setDestination("topic-demo")
                .setRoute("tag-a")
                .setShardingKey("order-2")
                .setPayload("payload-value");

        TransactionalMessageRecord record = TransactionalMessageRecord.from(MqType.RABBITMQ, message, "serialized");

        Assert.assertNull(record.getId());
        Assert.assertEquals("message-key-2", record.getMessageKey());
        Assert.assertEquals("topic-demo", record.getDestination());
        Assert.assertEquals("tag-a", record.getRoute());
        Assert.assertEquals("order-2", record.getShardingKey());
        Assert.assertEquals("serialized", record.getPayloadText());
        Assert.assertNull(record.getParentId());
        Assert.assertNull(record.getRootId());
    }

    @Test
    public void sendWithParentShouldPropagateParentAndRootIdentifiers() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        MessagePayloadSerializer serializer = new MessagePayloadSerializer() {
            @Override
            public String serialize(Object payload) {
                return "serialized-" + payload;
            }

            @Override
            public <T> T deserialize(String payloadText, Type targetType) {
                return null;
            }
        };
        MessagePublishService service = new MessagePublishService(repository, serializer, null,
                this.buildRouter(MqType.RABBITMQ));
        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setMessageKey("message-key-3")
                .setPayload("payload-value-3");
        ConsumeContext parentContext = new ConsumeContext()
                .setId("parent-1")
                .setRootId("root-1")
                .setMessageKey("message-key-parent")
                .setConsumerCode("consumer-1");

        String childId = service.sendWithParent(MqType.RABBITMQ, message, parentContext);

        Assert.assertNotNull(childId);
        Assert.assertEquals(childId, repository.savedRecord.getId());
        Assert.assertEquals("parent-1", repository.savedRecord.getParentId());
        Assert.assertEquals("root-1", repository.savedRecord.getRootId());
    }

    @Test
    public void sendShouldBeTransactional() throws Exception {
        Method method = MessagePublishService.class.getMethod("send", MqType.class, TransactionalMessage.class);

        Assert.assertNotNull(method.getAnnotation(Transactional.class));
    }

    @Test
    public void sendShouldFailBeforeSaveWhenMqTypeUnsupported() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        MessagePayloadSerializer serializer = new MessagePayloadSerializer() {
            @Override
            public String serialize(Object payload) {
                return "serialized-" + payload;
            }

            @Override
            public <T> T deserialize(String payloadText, Type targetType) {
                return null;
            }
        };
        MessagePublishService service = new MessagePublishService(repository, serializer, null,
                this.buildRouter(MqType.RABBITMQ));
        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setMessageKey("message-key-4")
                .setPayload("payload-value-4");

        try {
            service.send(MqType.KAFKA, message);
            Assert.fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException ex) {
            Assert.assertEquals("unsupported mqType: KAFKA", ex.getMessage());
        }

        Assert.assertNull(repository.savedRecord);
    }

    /**
     * 验证消费重试记录生成新 id 并保留原始消息 id 和链路
     */
    @Test
    public void scheduleConsumeRetryShouldPreserveOriginalMessageAndIncreaseRetryCount() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(), null,
                this.buildRouter(MqType.KAFKA));
        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setMessageKey("message-key-retry")
                .setProducerCode("producer-retry")
                .setDestination("topic.retry")
                .setPayload("payload-retry");
        ConsumeContext context = new ConsumeContext()
                .setId("attempt-2")
                .setOriginalMessageId("original-1")
                .setRetryCount(2)
                .setParentId("parent-1")
                .setRootId("root-1")
                .setConsumerCode("consumer-retry");

        boolean saved = service.scheduleConsumeRetry(MqType.KAFKA, message, context,
                Duration.ofMinutes(4), "business failed");

        Assert.assertTrue(saved);
        Assert.assertNotEquals("attempt-2", repository.retryRecord.getId());
        Assert.assertEquals("original-1", repository.retryRecord.getOriginalMessageId());
        Assert.assertEquals(Integer.valueOf(3), repository.retryRecord.getRetryCount());
        Assert.assertEquals("parent-1", repository.retryRecord.getParentId());
        Assert.assertEquals("root-1", repository.retryRecord.getRootId());
        Assert.assertEquals("consumer-retry", repository.retryRecord.getConsumerCode());
        Assert.assertEquals("business failed", repository.retryRecord.getLastError());
        Assert.assertTrue(repository.retryRecord.getNextDispatchTime().after(new Date()));
    }

    /**
     * 验证停止重试时直接保存死信历史记录。
     */
    @Test
    public void recordConsumeRetryStoppedShouldSaveDeadRecordDirectlyToHistory() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(), null,
                this.buildRouter(MqType.RABBITMQ));
        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setMessageKey("message-key-dead")
                .setDestination("queue.dead")
                .setPayload("payload-dead");
        ConsumeContext context = new ConsumeContext()
                .setId("attempt-dead")
                .setOriginalMessageId("original-dead")
                .setRetryCount(0)
                .setConsumerCode("consumer-dead");

        service.recordConsumeRetryStopped(MqType.RABBITMQ, message, context, "stop retry");

        Assert.assertEquals(org.rdlinux.transactionalmq.common.enums.MessageStatus.DEAD,
                repository.deadRetryRecord.getMessageStatus());
        Assert.assertNull(repository.deadRetryRecord.getNextDispatchTime());
        Assert.assertEquals(Integer.valueOf(1), repository.deadRetryRecord.getRetryCount());
        Assert.assertNull(repository.retryRecord);
        Assert.assertNull(repository.savedRecord);
    }

    /**
     * 验证死信历史唯一键冲突按已经归档处理。
     */
    @Test
    public void recordConsumeRetryStoppedShouldIgnoreDuplicateHistoryRecord() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        repository.duplicateDeadConsumeRetry = true;
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(), null,
                this.buildRouter(MqType.RABBITMQ));
        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setDestination("queue.dead")
                .setPayload("payload-dead");
        ConsumeContext context = new ConsumeContext()
                .setId("attempt-dead-duplicate")
                .setOriginalMessageId("original-dead-duplicate")
                .setRetryCount(2);

        service.recordConsumeRetryStopped(MqType.RABBITMQ, message, context, "stop retry");

        Assert.assertNull(repository.savedRecord);
        Assert.assertNull(repository.retryRecord);
        Assert.assertNull(repository.deadRetryRecord);
    }

    /**
     * 验证唯一重试键冲突按该轮记录已存在处理。
     */
    @Test
    public void scheduleConsumeRetryShouldTreatDuplicateKeyAsAlreadySaved() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        repository.duplicateConsumeRetry = true;
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(), null,
                this.buildRouter(MqType.KAFKA));
        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setDestination("topic.retry")
                .setPayload("payload-retry");
        ConsumeContext context = new ConsumeContext()
                .setId("attempt-duplicate")
                .setOriginalMessageId("original-duplicate")
                .setRetryCount(1);

        boolean saved = service.scheduleConsumeRetry(MqType.KAFKA, message, context,
                Duration.ofMinutes(1L), "business failed");

        Assert.assertFalse(saved);
    }

    /**
     * 验证高斯和达梦通用完整性异常中的唯一键冲突在重试和死信路径均可去重。
     */
    @Test
    public void consumeRetryShouldIgnoreUniqueSqlState() {
        this.assertConsumeRetryFailure(new DataIntegrityViolationException("gauss unique violation",
                new SQLException("unique violation", "23505")), true);
        this.assertConsumeRetryFailure(new DataIntegrityViolationException("dm unique violation",
                new SQLException("dm unique", "23000", -6602)), true);
    }

    /**
     * 验证嵌套原因链中的唯一键异常可被识别。
     */
    @Test
    public void consumeRetryShouldRecognizeNestedUniqueSqlState() {
        this.assertConsumeRetryFailure(new DataIntegrityViolationException("wrapped",
                new IllegalStateException(new SQLException("unique violation", "23505"))), true);
    }

    /**
     * 验证 JDBC nextException 链中的唯一键异常可被识别。
     */
    @Test
    public void consumeRetryShouldRecognizeChainedUniqueSqlState() {
        SQLException batchException = new SQLException("batch failed");
        batchException.setNextException(new SQLException("unique violation", "23505"));
        this.assertConsumeRetryFailure(new DataIntegrityViolationException("batch failed", batchException), true);
    }

    /**
     * 验证其他完整性错误原样抛出，不能误确认当前消息。
     */
    @Test
    public void consumeRetryShouldPropagateOtherIntegrityViolations() {
        for (String sqlState : new String[]{"23502", "23503", "23514", "23000", "22001", null}) {
            this.assertConsumeRetryFailure(new DataIntegrityViolationException("integrity violation",
                    new SQLException("integrity violation", sqlState)), false);
        }
    }

    /**
     * 验证异常文案不能作为唯一键冲突依据。
     */
    @Test
    public void consumeRetryShouldNotInferDuplicateFromErrorText() {
        this.assertConsumeRetryFailure(new DataIntegrityViolationException(
                "Duplicate key value violates unique constraint uk_txn_message_original_retry"), false);
    }

    /**
     * 验证基础时间段回放会重置匹配消息、唤醒派发线程并返回累计条数。
     */
    @Test
    public void replayShouldResetMatchedMessagesAndWakeupDispatch() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        Date t1 = new Date(System.currentTimeMillis() - 120_000L);
        Date t2 = new Date(System.currentTimeMillis() - 60_000L);
        repository.replayPages.add(Arrays.asList(
                new TransactionalMessageRecord().setId("msg-1").setUpdateTime(new Date(t1.getTime() + 1000L)),
                new TransactionalMessageRecord().setId("msg-2").setUpdateTime(new Date(t1.getTime() + 2000L))));
        AtomicInteger wakeupCalls = new AtomicInteger();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(),
                this.buildWakeupCounter(wakeupCalls), this.buildRouter(MqType.RABBITMQ));

        long replayed = service.replay(MqType.RABBITMQ, t1, t2);

        Assert.assertEquals(2L, replayed);
        Assert.assertEquals(1, wakeupCalls.get());
        Assert.assertEquals(1, repository.replayCandidateCalls);
        Assert.assertEquals(MqType.RABBITMQ, repository.lastReplayRequest.getMqType());
        Assert.assertEquals(t1, repository.lastReplayRequest.getStartTime());
        Assert.assertEquals(t2, repository.lastReplayRequest.getEndTime());
        Assert.assertEquals(Arrays.asList("msg-1", "msg-2"), repository.replayedIdBatches.get(0));
        Assert.assertNotNull(repository.lastReplayNextDispatchTime);
    }

    /**
     * 验证 Kafka 空白键按原值过滤，其他文本条件仍去除首尾空白。
     */
    @Test
    public void replayWithRequestShouldPreserveWhitespaceKafkaKey() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        Date startTime = new Date(System.currentTimeMillis() - 60_000L);
        Date endTime = new Date(System.currentTimeMillis() - 10_000L);
        TransactionalMessageRecord candidate = new TransactionalMessageRecord().setId("msg-k-1")
                .setUpdateTime(startTime);
        candidate.setDestination("order.topic");
        candidate.setRoute("   ");
        repository.replayPages.add(Collections.singletonList(candidate));
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(), null,
                this.buildRouter(MqType.KAFKA));
        MessageReplayRequest request = new MessageReplayRequest()
                .setMqType(MqType.KAFKA)
                .setStartTime(startTime)
                .setEndTime(endTime)
                .setDestination(" order.topic ")
                .setRoute("   ")
                .setProducerCode(" order-producer ");

        long replayed = service.replay(request);

        Assert.assertEquals(1L, replayed);
        Assert.assertEquals("order.topic", repository.lastReplayRequest.getDestination());
        Assert.assertEquals("   ", repository.lastReplayRequest.getRoute());
        Assert.assertEquals("order-producer", repository.lastReplayRequest.getProducerCode());
    }

    /**
     * 验证大批量回放按复合游标分批推进，且整体结束后仅唤醒一次派发线程。
     */
    @Test
    public void replayShouldPaginateByCompositeCursorAcrossBatches() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        Date startTime = new Date(System.currentTimeMillis() - 120_000L);
        Date endTime = new Date(System.currentTimeMillis() - 10_000L);
        List<TransactionalMessageRecord> firstPage = new ArrayList<TransactionalMessageRecord>(500);
        Date lastPageOneTime = new Date(startTime.getTime() + 5000L);
        for (int index = 0; index < 500; index++) {
            String id = String.format("msg-%04d", index);
            firstPage.add(new TransactionalMessageRecord().setId(id).setUpdateTime(lastPageOneTime));
        }
        List<TransactionalMessageRecord> secondPage = Collections.singletonList(
                new TransactionalMessageRecord().setId("msg-0500").setUpdateTime(new Date(startTime.getTime() + 6000L)));
        repository.replayPages.add(firstPage);
        repository.replayPages.add(secondPage);
        AtomicInteger wakeupCalls = new AtomicInteger();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(),
                this.buildWakeupCounter(wakeupCalls), this.buildRouter(MqType.RABBITMQ));

        long replayed = service.replay(MqType.RABBITMQ, startTime, endTime);

        Assert.assertEquals(501L, replayed);
        Assert.assertEquals(2, repository.replayCandidateCalls);
        Assert.assertEquals(1, wakeupCalls.get());
        Assert.assertNull(repository.capturedAfterUpdateTimes.get(0));
        Assert.assertNull(repository.capturedAfterIds.get(0));
        Assert.assertEquals(lastPageOneTime, repository.capturedAfterUpdateTimes.get(1));
        Assert.assertEquals("msg-0499", repository.capturedAfterIds.get(1));
    }

    /**
     * 验证未来结束时间会被钳制到回放开始时刻，且完全位于未来的时间窗直接返回 0。
     */
    @Test
    public void replayShouldClampFutureEndTimeAndSkipFutureStartTime() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(), null,
                this.buildRouter(MqType.RABBITMQ));
        Date pastStart = new Date(System.currentTimeMillis() - 30_000L);
        Date futureEnd = new Date(System.currentTimeMillis() + 300_000L);
        long beforeCall = System.currentTimeMillis();

        long clampedResult = service.replay(MqType.RABBITMQ, pastStart, futureEnd);

        long afterCall = System.currentTimeMillis();
        Assert.assertEquals(0L, clampedResult);
        Assert.assertEquals(1, repository.replayCandidateCalls);
        Assert.assertTrue(repository.lastReplayRequest.getEndTime().getTime() >= beforeCall);
        Assert.assertTrue(repository.lastReplayRequest.getEndTime().getTime() <= afterCall);

        Date futureStart = new Date(System.currentTimeMillis() + 60_000L);
        long futureResult = service.replay(MqType.RABBITMQ, futureStart, futureEnd);

        Assert.assertEquals(0L, futureResult);
        Assert.assertEquals(1, repository.replayCandidateCalls);
    }

    /**
     * 验证回放会拒绝非法请求参数且不访问仓储。
     */
    @Test
    public void replayShouldRejectInvalidArgumentsBeforeQuerying() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(), null,
                this.buildRouter(MqType.RABBITMQ));
        Date now = new Date();
        Date earlier = new Date(now.getTime() - 10_000L);
        MessageReplayRequest[] invalidRequests = new MessageReplayRequest[]{
                null,
                new MessageReplayRequest().setStartTime(earlier).setEndTime(now),
                new MessageReplayRequest().setMqType(MqType.KAFKA).setStartTime(earlier).setEndTime(now),
                new MessageReplayRequest().setMqType(MqType.RABBITMQ).setEndTime(now),
                new MessageReplayRequest().setMqType(MqType.RABBITMQ).setStartTime(earlier),
                new MessageReplayRequest().setMqType(MqType.RABBITMQ).setStartTime(now).setEndTime(earlier)
        };

        for (MessageReplayRequest request : invalidRequests) {
            try {
                service.replay(request);
                Assert.fail("expected IllegalArgumentException");
            } catch (IllegalArgumentException expected) {
                Assert.assertEquals(0, repository.replayCandidateCalls);
            }
        }
    }

    /**
     * 验证回放方法标注 MANDATORY 事务，且仓储回放与历史回放 SPI 方法均非 default。
     *
     * @throws Exception 反射读取方法失败
     */
    @Test
    public void replayShouldRequireMandatoryTransactionAndRepositoryMethodsShouldNotBeDefault() throws Exception {
        Method simpleReplay = MessagePublishService.class.getMethod("replay", MqType.class, Date.class, Date.class);
        Method filteredReplay = MessagePublishService.class.getMethod("replay", MessageReplayRequest.class);
        Method findCandidates = TransactionalMessageRepository.class.getMethod("findReplayCandidates",
                MessageReplayRequest.class, Date.class, String.class, int.class);
        Method resetReplay = TransactionalMessageRepository.class.getMethod("resetMessagesForReplay",
                List.class, Date.class);
        Method findHistoryCandidates = TransactionalMessageRepository.class.getMethod("findHistoryReplayCandidates",
                MessageReplayRequest.class, Date.class, String.class, int.class);
        Method restoreHistoryBatch = TransactionalMessageRepository.class.getMethod(
                "restoreHistoryMessagesForReplayBatch", List.class, Date.class);
        Method restoreHistorySingle = TransactionalMessageRepository.class.getMethod(
                "restoreHistoryMessageForReplay", TransactionalMessageRecord.class, Date.class);

        Transactional simpleTx = simpleReplay.getAnnotation(Transactional.class);
        Transactional filteredTx = filteredReplay.getAnnotation(Transactional.class);
        Assert.assertNotNull(simpleTx);
        Assert.assertEquals(Propagation.MANDATORY, simpleTx.propagation());
        Assert.assertEquals(1, simpleTx.rollbackFor().length);
        Assert.assertEquals(Exception.class, simpleTx.rollbackFor()[0]);
        Assert.assertNotNull(filteredTx);
        Assert.assertEquals(Propagation.MANDATORY, filteredTx.propagation());
        Assert.assertEquals(1, filteredTx.rollbackFor().length);
        Assert.assertEquals(Exception.class, filteredTx.rollbackFor()[0]);

        Assert.assertFalse(findCandidates.isDefault());
        Assert.assertFalse(resetReplay.isDefault());
        Assert.assertFalse(findHistoryCandidates.isDefault());
        Assert.assertFalse(restoreHistoryBatch.isDefault());
        Assert.assertFalse(restoreHistorySingle.isDefault());
    }

    /**
     * 验证默认包含历史表时先回放主表、再回放历史表并累加条数，且仅唤醒一次派发线程。
     */
    @Test
    public void replayShouldProcessActiveThenHistoryAndWakeupOnceWhenIncludeHistoryIsDefault() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        Date startTime = new Date(System.currentTimeMillis() - 120_000L);
        Date endTime = new Date(System.currentTimeMillis() - 10_000L);
        repository.replayPages.add(Collections.singletonList(
                new TransactionalMessageRecord().setId("active-1").setUpdateTime(new Date(startTime.getTime() + 1000L))));
        repository.historyReplayPages.add(Arrays.asList(
                new TransactionalMessageRecord().setId("his-1").setUpdateTime(new Date(startTime.getTime() + 2000L)),
                new TransactionalMessageRecord().setId("his-2").setUpdateTime(new Date(startTime.getTime() + 3000L))));
        AtomicInteger wakeupCalls = new AtomicInteger();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(),
                this.buildWakeupCounter(wakeupCalls), this.buildRouter(MqType.RABBITMQ));

        long totalReplayed = service.replay(MqType.RABBITMQ, startTime, endTime);

        Assert.assertEquals(3L, totalReplayed);
        Assert.assertEquals(1, wakeupCalls.get());
        Assert.assertEquals(Arrays.asList(
                "findReplayCandidates",
                "resetMessagesForReplay",
                "findHistoryReplayCandidates",
                "restoreHistoryMessagesForReplayBatch"), repository.callSequence);
        Assert.assertTrue(repository.lastHistoryReplayRequest.isIncludeHistory());
        Assert.assertEquals(Arrays.asList("his-1", "his-2"), repository.restoredHistoryBatchIdLists.get(0));
        Assert.assertNotNull(repository.lastHistoryNextDispatchTime);
    }

    /**
     * 验证 includeHistory 为 false 时跳过历史表查询与搬迁。
     */
    @Test
    public void replayShouldSkipHistoryWhenIncludeHistoryIsFalse() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        Date startTime = new Date(System.currentTimeMillis() - 120_000L);
        Date endTime = new Date(System.currentTimeMillis() - 10_000L);
        repository.replayPages.add(Collections.singletonList(
                new TransactionalMessageRecord().setId("active-1").setUpdateTime(new Date(startTime.getTime() + 1000L))));
        repository.historyReplayPages.add(Collections.singletonList(
                new TransactionalMessageRecord().setId("his-1").setUpdateTime(new Date(startTime.getTime() + 2000L))));
        AtomicInteger wakeupCalls = new AtomicInteger();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(),
                this.buildWakeupCounter(wakeupCalls), this.buildRouter(MqType.KAFKA));

        long totalReplayed = service.replay(new MessageReplayRequest()
                .setMqType(MqType.KAFKA)
                .setStartTime(startTime)
                .setEndTime(endTime)
                .setIncludeHistory(false));

        Assert.assertEquals(1L, totalReplayed);
        Assert.assertEquals(1, wakeupCalls.get());
        Assert.assertEquals(0, repository.historyReplayCandidateCalls);
        Assert.assertTrue(repository.restoredHistoryBatchIdLists.isEmpty());
    }

    /**
     * 验证历史表多批回放按 200 条/批及复合游标 (updateTime, id) 分页推进。
     */
    @Test
    public void replayHistoryShouldPaginateByCompositeCursorAcross200RecordBatches() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        Date startTime = new Date(System.currentTimeMillis() - 120_000L);
        Date endTime = new Date(System.currentTimeMillis() - 10_000L);
        List<TransactionalMessageRecord> firstPage = new ArrayList<TransactionalMessageRecord>(200);
        Date lastPageOneTime = new Date(startTime.getTime() + 4000L);
        for (int index = 0; index < 200; index++) {
            String id = String.format("his-%04d", index);
            firstPage.add(new TransactionalMessageRecord().setId(id).setUpdateTime(lastPageOneTime));
        }
        List<TransactionalMessageRecord> secondPage = Collections.singletonList(
                new TransactionalMessageRecord().setId("his-0200").setUpdateTime(new Date(startTime.getTime() + 5000L)));
        repository.historyReplayPages.add(firstPage);
        repository.historyReplayPages.add(secondPage);
        AtomicInteger wakeupCalls = new AtomicInteger();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(),
                this.buildWakeupCounter(wakeupCalls), this.buildRouter(MqType.RABBITMQ));

        long totalReplayed = service.replay(MqType.RABBITMQ, startTime, endTime);

        Assert.assertEquals(201L, totalReplayed);
        Assert.assertEquals(1, wakeupCalls.get());
        Assert.assertEquals(2, repository.historyReplayCandidateCalls);
        Assert.assertEquals(Arrays.asList(Integer.valueOf(200), Integer.valueOf(200)),
                repository.capturedHistoryLimits);
        Assert.assertNull(repository.capturedHistoryAfterUpdateTimes.get(0));
        Assert.assertNull(repository.capturedHistoryAfterIds.get(0));
        Assert.assertEquals(lastPageOneTime, repository.capturedHistoryAfterUpdateTimes.get(1));
        Assert.assertEquals("his-0199", repository.capturedHistoryAfterIds.get(1));
    }

    /**
     * 验证批量搬迁抛出多数据库结构化唯一键冲突（含 BatchUpdateException nextException）时回退逐条搬迁并跳过冲突记录。
     */
    @Test
    public void replayHistoryShouldFallbackToSingleRestoreOnDuplicateKeyExceptions() {
        SQLException pgNext = new SQLException("pg unique", "23505");
        BatchUpdateException pgBatch = new BatchUpdateException("batch", new int[0]);
        pgBatch.setNextException(pgNext);

        SQLException mysqlNext = new SQLException("mysql dup", "23000", 1062);
        BatchUpdateException mysqlBatch = new BatchUpdateException("batch", new int[0]);
        mysqlBatch.setNextException(mysqlNext);

        SQLException oracleSql = new SQLException("oracle dup", "23000", 1);
        SQLException dmSql = new SQLException("dm unique", "23000", -6602);
        SQLException sqlServerConstraint = new SQLException("sqlserver dup 2627", "23000", 2627);
        SQLException sqlServerIndex = new SQLException("sqlserver dup 2601", "23000", 2601);

        DataIntegrityViolationException[] batchFailures = new DataIntegrityViolationException[]{
                new DataIntegrityViolationException("pg batch", pgBatch),
                new DataIntegrityViolationException("mysql batch", mysqlBatch),
                new DataIntegrityViolationException("oracle", oracleSql),
                new DataIntegrityViolationException("dm", dmSql),
                new DataIntegrityViolationException("sqlserver 2627", sqlServerConstraint),
                new DataIntegrityViolationException("sqlserver 2601", sqlServerIndex)
        };

        for (int index = 0; index < batchFailures.length; index++) {
            DataIntegrityViolationException batchFailure = batchFailures[index];
            CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
            Date startTime = new Date(System.currentTimeMillis() - 120_000L);
            Date endTime = new Date(System.currentTimeMillis() - 10_000L);
            Date t1 = new Date(startTime.getTime() + 1000L);
            Date t2 = new Date(startTime.getTime() + 2000L);
            repository.historyReplayPages.add(Arrays.asList(
                    new TransactionalMessageRecord().setId("his-b").setUpdateTime(t1),
                    new TransactionalMessageRecord().setId("his-a").setUpdateTime(t2)));
            repository.historyBatchFailure = batchFailure;
            repository.historySingleDuplicateIds.add("his-a");
            if (index == 3) {
                repository.historySingleDuplicateFailure = new DataIntegrityViolationException("dm single unique",
                        new SQLException("dm unique", "23000", -6602));
            }
            AtomicInteger wakeupCalls = new AtomicInteger();
            MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(),
                    this.buildWakeupCounter(wakeupCalls), this.buildRouter(MqType.RABBITMQ));

            long replayed = service.replay(MqType.RABBITMQ, startTime, endTime);

            Assert.assertEquals(1L, replayed);
            Assert.assertEquals(1, wakeupCalls.get());
            Assert.assertEquals(Arrays.asList("his-a", "his-b"), repository.restoredHistorySingleIds);
        }
    }

    /**
     * 验证多批历史回放第 1 批回退逐条按 id 排序副本时，不污染第 2 批原始末条游标 (updateTime, id)。
     */
    @Test
    public void replayHistoryShouldPreserveOriginalLastCandidateCursorAfterSingleFallbackSort() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        Date startTime = new Date(System.currentTimeMillis() - 120_000L);
        Date endTime = new Date(System.currentTimeMillis() - 10_000L);
        List<TransactionalMessageRecord> firstPage = new ArrayList<TransactionalMessageRecord>(200);
        for (int index = 0; index < 199; index++) {
            String id = String.format("his-%04d", index + 100);
            firstPage.add(new TransactionalMessageRecord()
                    .setId(id)
                    .setUpdateTime(new Date(startTime.getTime() + 1000L + index)));
        }
        Date lastPageOneTime = new Date(startTime.getTime() + 5000L);
        firstPage.add(new TransactionalMessageRecord()
                .setId("his-0001")
                .setUpdateTime(lastPageOneTime));
        List<TransactionalMessageRecord> secondPage = Collections.singletonList(
                new TransactionalMessageRecord()
                        .setId("his-0999")
                        .setUpdateTime(new Date(startTime.getTime() + 6000L)));
        repository.historyReplayPages.add(firstPage);
        repository.historyReplayPages.add(secondPage);
        repository.historyBatchFailure = new HistoryReplayBatchFallbackException("partial claim on first batch");
        repository.historyBatchFailureCalls = 1;
        AtomicInteger wakeupCalls = new AtomicInteger();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(),
                this.buildWakeupCounter(wakeupCalls), this.buildRouter(MqType.RABBITMQ));

        long totalReplayed = service.replay(MqType.RABBITMQ, startTime, endTime);

        Assert.assertEquals(201L, totalReplayed);
        Assert.assertEquals(1, wakeupCalls.get());
        Assert.assertEquals(2, repository.historyReplayCandidateCalls);
        Assert.assertEquals(200, repository.restoredHistorySingleIds.size());
        Assert.assertEquals("his-0001", repository.restoredHistorySingleIds.get(0));
        Assert.assertEquals("his-0298", repository.restoredHistorySingleIds.get(199));
        Assert.assertEquals(lastPageOneTime, repository.capturedHistoryAfterUpdateTimes.get(1));
        Assert.assertEquals("his-0001", repository.capturedHistoryAfterIds.get(1));
    }

    /**
     * 验证批量搬迁抛出部分并发抢占信号异常时回退逐条搬迁，并按单条返回数累计。
     */
    @Test
    public void replayHistoryShouldFallbackToSingleRestoreOnPartialConcurrentClaim() {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        Date startTime = new Date(System.currentTimeMillis() - 120_000L);
        Date endTime = new Date(System.currentTimeMillis() - 10_000L);
        repository.historyReplayPages.add(Arrays.asList(
                new TransactionalMessageRecord().setId("his-3").setUpdateTime(new Date(startTime.getTime() + 1000L)),
                new TransactionalMessageRecord().setId("his-1").setUpdateTime(new Date(startTime.getTime() + 2000L)),
                new TransactionalMessageRecord().setId("his-2").setUpdateTime(new Date(startTime.getTime() + 3000L))));
        repository.historyBatchFailure = new HistoryReplayBatchFallbackException("partial claim");
        repository.historySingleClaimedZeroIds.add("his-2");
        AtomicInteger wakeupCalls = new AtomicInteger();
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(),
                this.buildWakeupCounter(wakeupCalls), this.buildRouter(MqType.RABBITMQ));

        long replayed = service.replay(MqType.RABBITMQ, startTime, endTime);

        Assert.assertEquals(2L, replayed);
        Assert.assertEquals(1, wakeupCalls.get());
        Assert.assertEquals(Arrays.asList("his-1", "his-2", "his-3"), repository.restoredHistorySingleIds);
    }

    /**
     * 验证批量阶段与逐条阶段遇到非唯一键完整性异常时原样抛出，绝不吞掉。
     */
    @Test
    public void replayHistoryShouldPropagateNonDuplicateIntegrityViolations() {
        DataIntegrityViolationException[] nonDuplicateFailures = new DataIntegrityViolationException[]{
                new DataIntegrityViolationException("not null", new SQLException("not null", "23502")),
                new DataIntegrityViolationException("too long", new SQLException("too long", "22001")),
                new DataIntegrityViolationException("generic 23000", new SQLException("generic", "23000", 0))
        };

        for (DataIntegrityViolationException failure : nonDuplicateFailures) {
            CapturingTransactionalMessageRepository batchRepo = new CapturingTransactionalMessageRepository();
            Date startTime = new Date(System.currentTimeMillis() - 120_000L);
            Date endTime = new Date(System.currentTimeMillis() - 10_000L);
            batchRepo.historyReplayPages.add(Collections.singletonList(
                    new TransactionalMessageRecord().setId("his-1").setUpdateTime(startTime)));
            batchRepo.historyBatchFailure = failure;
            AtomicInteger wakeupCalls = new AtomicInteger();
            MessagePublishService batchService = new MessagePublishService(batchRepo, this.buildSerializer(),
                    this.buildWakeupCounter(wakeupCalls), this.buildRouter(MqType.RABBITMQ));

            try {
                batchService.replay(MqType.RABBITMQ, startTime, endTime);
                Assert.fail("expected non-duplicate DataIntegrityViolationException from batch");
            } catch (DataIntegrityViolationException ex) {
                Assert.assertSame(failure, ex);
                Assert.assertEquals(0, wakeupCalls.get());
                Assert.assertTrue(batchRepo.restoredHistorySingleIds.isEmpty());
            }

            CapturingTransactionalMessageRepository singleRepo = new CapturingTransactionalMessageRepository();
            singleRepo.historyReplayPages.add(Collections.singletonList(
                    new TransactionalMessageRecord().setId("his-1").setUpdateTime(startTime)));
            singleRepo.historyBatchFailure = new HistoryReplayBatchFallbackException("partial claim");
            singleRepo.historySingleFailure = failure;
            MessagePublishService singleService = new MessagePublishService(singleRepo, this.buildSerializer(),
                    this.buildWakeupCounter(wakeupCalls), this.buildRouter(MqType.RABBITMQ));

            try {
                singleService.replay(MqType.RABBITMQ, startTime, endTime);
                Assert.fail("expected non-duplicate DataIntegrityViolationException from single restore");
            } catch (DataIntegrityViolationException ex) {
                Assert.assertSame(failure, ex);
                Assert.assertEquals(0, wakeupCalls.get());
            }
        }
    }

    /**
     * 检查两条重试保存路径对数据库异常的处理。
     *
     * @param failure 模拟数据库异常
     * @param duplicate 是否为可忽略的唯一键冲突
     */
    private void assertConsumeRetryFailure(DataIntegrityViolationException failure, boolean duplicate) {
        CapturingTransactionalMessageRepository repository = new CapturingTransactionalMessageRepository();
        repository.consumeRetryFailure = failure;
        MessagePublishService service = new MessagePublishService(repository, this.buildSerializer(), null,
                this.buildRouter(MqType.RABBITMQ));
        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setDestination("queue.retry").setPayload("payload-retry");
        ConsumeContext context = new ConsumeContext().setId("attempt-1").setOriginalMessageId("original-1");
        try {
            Assert.assertFalse(service.scheduleConsumeRetry(MqType.RABBITMQ, message, context,
                    Duration.ofMinutes(1), "business failed"));
            Assert.assertTrue("non-duplicate retry failure must propagate", duplicate);
        } catch (DataIntegrityViolationException ex) {
            Assert.assertFalse("duplicate retry failure must be ignored", duplicate);
            Assert.assertSame(failure, ex);
        }
        try {
            service.recordConsumeRetryStopped(MqType.RABBITMQ, message, context, "stop retry");
            Assert.assertTrue("non-duplicate history failure must propagate", duplicate);
        } catch (DataIntegrityViolationException ex) {
            Assert.assertFalse("duplicate history failure must be ignored", duplicate);
            Assert.assertSame(failure, ex);
        }
        Assert.assertNull(repository.retryRecord);
        Assert.assertNull(repository.deadRetryRecord);
    }

    /**
     * 构建测试序列化器
     *
     * @return 测试序列化器
     */
    private MessagePayloadSerializer buildSerializer() {
        return new MessagePayloadSerializer() {
            @Override
            public String serialize(Object payload) {
                return "serialized-" + payload;
            }

            @Override
            public <T> T deserialize(String payloadText, Type targetType) {
                return null;
            }
        };
    }

    private MessageDispatchWakeupService buildWakeupCounter(AtomicInteger wakeupCalls) {
        return new MessageDispatchWakeupService() {
            @Override
            public void wakeup() {
                wakeupCalls.incrementAndGet();
            }

            @Override
            public void await(long timeoutMillis) {
            }
        };
    }

    private MqProducerRouter buildRouter(MqType mqType) {
        return new MqProducerRouter(Collections.<MqProducerAdapter>singletonList(new MqProducerAdapter() {
            @Override
            public MqType supportMqType() {
                return mqType;
            }

            @Override
            public void send(org.rdlinux.transactionalmq.core.model.DispatchMessage message) {
            }
        }));
    }

    private static class CapturingTransactionalMessageRepository implements TransactionalMessageRepository {

        private TransactionalMessageRecord savedRecord;
        private TransactionalMessageRecord retryRecord;
        /**
         * 捕获的死信历史记录。
         */
        private TransactionalMessageRecord deadRetryRecord;
        private boolean duplicateConsumeRetry;
        /**
         * 是否模拟死信历史记录唯一键冲突。
         */
        private boolean duplicateDeadConsumeRetry;

        /**
         * 模拟重试主表和死信历史表的数据完整性异常。
         */
        private DataIntegrityViolationException consumeRetryFailure;
        private final List<List<TransactionalMessageRecord>> replayPages =
                new ArrayList<List<TransactionalMessageRecord>>();
        private int replayCandidateCalls;
        private MessageReplayRequest lastReplayRequest;
        private final List<Date> capturedAfterUpdateTimes = new ArrayList<Date>();
        private final List<String> capturedAfterIds = new ArrayList<String>();
        private final List<List<String>> replayedIdBatches = new ArrayList<List<String>>();
        private Date lastReplayNextDispatchTime;
        private final List<List<TransactionalMessageRecord>> historyReplayPages =
                new ArrayList<List<TransactionalMessageRecord>>();
        private int historyReplayCandidateCalls;
        private MessageReplayRequest lastHistoryReplayRequest;
        private final List<Date> capturedHistoryAfterUpdateTimes = new ArrayList<Date>();
        private final List<String> capturedHistoryAfterIds = new ArrayList<String>();
        private final List<Integer> capturedHistoryLimits = new ArrayList<Integer>();
        private final List<List<String>> restoredHistoryBatchIdLists = new ArrayList<List<String>>();
        private final List<String> restoredHistorySingleIds = new ArrayList<String>();
        private final List<String> historySingleDuplicateIds = new ArrayList<String>();
        private final List<String> historySingleClaimedZeroIds = new ArrayList<String>();
        private RuntimeException historyBatchFailure;
        private int historyBatchFailureCalls = Integer.MAX_VALUE;
        private RuntimeException historySingleFailure;
        private RuntimeException historySingleDuplicateFailure;
        private Date lastHistoryNextDispatchTime;
        private final List<String> callSequence = new ArrayList<String>();

        @Override
        public TransactionalMessageRecord save(TransactionalMessageRecord record) {
            this.savedRecord = record;
            return record;
        }

        /**
         * 捕获消费重试记录，或模拟数据库保存异常。
         *
         * @param record 消费重试记录
         */
        @Override
        public void saveConsumeRetry(TransactionalMessageRecord record) {
            if (this.consumeRetryFailure != null) {
                throw this.consumeRetryFailure;
            }
            if (this.duplicateConsumeRetry) {
                throw new DuplicateKeyException("duplicate consume retry");
            }
            this.retryRecord = record;
        }

        /**
         * 捕获死信历史记录，或模拟唯一键冲突。
         *
         * @param record 死信记录
         */
        @Override
        public void saveDeadConsumeRetry(TransactionalMessageRecord record) {
            if (this.consumeRetryFailure != null) {
                throw this.consumeRetryFailure;
            }
            if (this.duplicateDeadConsumeRetry) {
                throw new DuplicateKeyException("duplicate dead consume retry");
            }
            this.deadRetryRecord = record;
        }

        @Override
        public List<TransactionalMessageRecord> findDispatchCandidates(int limit) {
            return Collections.emptyList();
        }

        @Override
        public TransactionalMessageRecord claimDispatchMessage(TransactionalMessageRecord record) {
            return null;
        }

        @Override
        public void markDispatchSuccess(List<TransactionalMessageRecord> records) {
        }

        @Override
        public void markDispatchFailed(List<TransactionalMessageRecord> records) {
        }

        @Override
        public List<TransactionalMessageRecord> findSuccessCleanupCandidates(Date cleanupBefore, int limit) {
            return Collections.emptyList();
        }

        @Override
        public int archiveSuccessMessage(TransactionalMessageRecord record, Date cleanupBefore) {
            return 0;
        }

        @Override
        public List<TransactionalMessageRecord> findReplayCandidates(MessageReplayRequest request,
                                                                     Date afterUpdateTime, String afterId, int limit) {
            this.callSequence.add("findReplayCandidates");
            int pageIndex = this.replayCandidateCalls++;
            this.lastReplayRequest = request;
            this.capturedAfterUpdateTimes.add(afterUpdateTime);
            this.capturedAfterIds.add(afterId);
            if (pageIndex < this.replayPages.size()) {
                return this.replayPages.get(pageIndex);
            }
            return Collections.emptyList();
        }

        @Override
        public int resetMessagesForReplay(List<String> ids, Date nextDispatchTime) {
            this.callSequence.add("resetMessagesForReplay");
            this.replayedIdBatches.add(ids);
            this.lastReplayNextDispatchTime = nextDispatchTime;
            return ids.size();
        }

        @Override
        public List<TransactionalMessageRecord> findHistoryReplayCandidates(MessageReplayRequest request,
                                                                            Date afterUpdateTime, String afterId,
                                                                            int limit) {
            this.callSequence.add("findHistoryReplayCandidates");
            int pageIndex = this.historyReplayCandidateCalls++;
            this.lastHistoryReplayRequest = request;
            this.capturedHistoryAfterUpdateTimes.add(afterUpdateTime);
            this.capturedHistoryAfterIds.add(afterId);
            this.capturedHistoryLimits.add(Integer.valueOf(limit));
            if (pageIndex < this.historyReplayPages.size()) {
                return this.historyReplayPages.get(pageIndex);
            }
            return Collections.emptyList();
        }

        @Override
        public int restoreHistoryMessagesForReplayBatch(List<TransactionalMessageRecord> records,
                                                        Date nextDispatchTime) {
            this.callSequence.add("restoreHistoryMessagesForReplayBatch");
            List<String> ids = new ArrayList<String>(records.size());
            for (TransactionalMessageRecord record : records) {
                ids.add(record.getId());
            }
            this.restoredHistoryBatchIdLists.add(ids);
            this.lastHistoryNextDispatchTime = nextDispatchTime;
            if (this.historyBatchFailure != null && this.historyBatchFailureCalls > 0) {
                this.historyBatchFailureCalls--;
                throw this.historyBatchFailure;
            }
            return records.size();
        }

        @Override
        public int restoreHistoryMessageForReplay(TransactionalMessageRecord record, Date nextDispatchTime) {
            this.callSequence.add("restoreHistoryMessageForReplay");
            this.restoredHistorySingleIds.add(record.getId());
            this.lastHistoryNextDispatchTime = nextDispatchTime;
            if (this.historySingleFailure != null) {
                throw this.historySingleFailure;
            }
            if (this.historySingleDuplicateIds.contains(record.getId())) {
                if (this.historySingleDuplicateFailure != null) {
                    throw this.historySingleDuplicateFailure;
                }
                throw new DuplicateKeyException("duplicate single history record: " + record.getId());
            }
            if (this.historySingleClaimedZeroIds.contains(record.getId())) {
                return 0;
            }
            return 1;
        }
    }
}
