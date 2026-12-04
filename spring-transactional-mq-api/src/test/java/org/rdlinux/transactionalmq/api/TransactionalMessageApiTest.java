package org.rdlinux.transactionalmq.api;

import org.junit.Assert;
import org.junit.Test;
import org.rdlinux.transactionalmq.api.consumer.ConsumeHandleContext;
import org.rdlinux.transactionalmq.api.consumer.TransactionalMessageConsumer;
import org.rdlinux.transactionalmq.api.model.ConsumeContext;
import org.rdlinux.transactionalmq.api.model.MessageReplayRequest;
import org.rdlinux.transactionalmq.api.model.TransactionalMessage;
import org.rdlinux.transactionalmq.api.producer.TransactionalMessageSender;
import org.rdlinux.transactionalmq.api.serialize.MessagePayloadSerializer;
import org.rdlinux.transactionalmq.common.enums.MqType;

import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

/**
 * API 模型与接口测试
 */
public class TransactionalMessageApiTest {

    /**
     * 验证事务消息支持链式设置
     */
    @Test
    public void transactionalMessageShouldSupportChainedSetters() {
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("traceId", "trace-1");

        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setId("msg-1")
                .setMessageKey("message-key-1")
                .setProducerCode("producer-1")
                .setDestination("demo.exchange")
                .setRoute("demo.route")
                .setShardingKey("order-1")
                .setPayload("payload-value")
                .setHeaders(headers)
                .setBizKey("biz-1");

        Assert.assertEquals("msg-1", message.getId());
        Assert.assertEquals("message-key-1", message.getMessageKey());
        Assert.assertEquals("producer-1", message.getProducerCode());
        Assert.assertEquals("demo.exchange", message.getDestination());
        Assert.assertEquals("demo.route", message.getRoute());
        Assert.assertEquals("order-1", message.getShardingKey());
        Assert.assertEquals("payload-value", message.getPayload());
        Assert.assertEquals("trace-1", message.getHeaders().get("traceId"));
        Assert.assertEquals("biz-1", message.getBizKey());

        headers.put("traceId", "trace-2");
        Assert.assertEquals("trace-1", message.getHeaders().get("traceId"));

        Map<String, String> exposedHeaders = message.getHeaders();
        exposedHeaders.put("newKey", "newValue");
        Assert.assertFalse(message.getHeaders().containsKey("newKey"));
    }

    /**
     * 验证接口签名能够正常编译和使用
     */
    @Test
    public void interfacesShouldCompileAndWork() {
        final String[] observedConsumerCode = new String[1];
        final String[] observedBeforePayload = new String[1];
        final String[] observedPayload = new String[1];

        TransactionalMessageConsumer<String> consumer = new TransactionalMessageConsumer<String>() {
            @Override
            public String getQueueName() {
                return "queue.consumer.1";
            }

            @Override
            public MqType getSupportMqType() {
                return MqType.RABBITMQ;
            }

            @Override
            public String consumerCode() {
                return "consumer-1";
            }

            @Override
            public void beforeTransaction(ConsumeContext context, ConsumeHandleContext handleContext, String payload) {
                observedBeforePayload[0] = payload;
            }

            @Override
            public void consume(ConsumeContext context, ConsumeHandleContext handleContext, String payload) {
                observedConsumerCode[0] = context.getConsumerCode();
                observedPayload[0] = payload;
            }
        };

        TransactionalMessageSender sender = new TransactionalMessageSender() {
            @Override
            public <T> String send(MqType mqType, TransactionalMessage<T> message) {
                return mqType.name() + "-msg-2";
            }

            @Override
            public <T> String sendWithParent(MqType mqType, TransactionalMessage<T> message,
                                             ConsumeContext parentContext) {
                return mqType.name() + "-" + parentContext.getId() + "-child";
            }

            @Override
            public long replay(MqType mqType, Date startTime, Date endTime) {
                return mqType == MqType.RABBITMQ && startTime != null && endTime != null ? 2L : 0L;
            }

            @Override
            public long replay(MessageReplayRequest request) {
                return request == null ? 0L : 3L;
            }
        };

        MessagePayloadSerializer serializer = new MessagePayloadSerializer() {
            @Override
            public String serialize(Object payload) {
                return payload == null ? null : payload.toString();
            }

            @Override
            public <T> T deserialize(String payloadText, Type targetType) {
                return null;
            }
        };

        TransactionalMessage<String> message = new TransactionalMessage<String>()
                .setMessageKey("message-key-1")
                .setPayload("payload-value");
        ConsumeContext context = new ConsumeContext()
                .setId("msg-1")
                .setRootId("root-1")
                .setMessageKey("message-key-1")
                .setConsumerCode(consumer.consumerCode());

        consumer.beforeTransaction(context, ConsumeHandleContext.DEFAULT(), message.getPayload());
        consumer.consume(context, ConsumeHandleContext.DEFAULT(), message.getPayload());

        String messageId = sender.send(MqType.RABBITMQ, message);
        String childMessageId = sender.sendWithParent(MqType.RABBITMQ, message, context);

        Assert.assertEquals("consumer-1", observedConsumerCode[0]);
        Assert.assertEquals("payload-value", observedBeforePayload[0]);
        Assert.assertEquals("payload-value", observedPayload[0]);
        Assert.assertEquals("queue.consumer.1", consumer.getQueueName());
        Assert.assertEquals(MqType.RABBITMQ, consumer.getSupportMqType());
        Assert.assertEquals(1, consumer.getMinConcurrency());
        Assert.assertEquals(1, consumer.getMaxConcurrency());
        Assert.assertTrue(consumer.getConsumeRetryPolicy().isNativeNack());
        Assert.assertEquals("RABBITMQ-msg-2", messageId);
        Assert.assertEquals("RABBITMQ-msg-1-child", childMessageId);
        Assert.assertEquals("root-1", context.getRootId());
        Assert.assertEquals("payload-value", serializer.serialize(message.getPayload()));

        Type targetType = new ParameterizedType() {
            @Override
            public Type[] getActualTypeArguments() {
                return new Type[]{String.class};
            }

            @Override
            public Type getRawType() {
                return java.util.List.class;
            }

            @Override
            public Type getOwnerType() {
                return null;
            }
        };
        Assert.assertNull(serializer.deserialize("[]", targetType));
        Assert.assertNull(serializer.deserialize("[]", String.class));
    }

    @Test
    public void consumeContextShouldUseDefensiveHeadersCopy() {
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("traceId", "trace-1");

        ConsumeContext context = new ConsumeContext().setHeaders(headers);

        headers.put("traceId", "trace-2");
        Assert.assertEquals("trace-1", context.getHeaders().get("traceId"));

        Map<String, String> exposedHeaders = context.getHeaders();
        exposedHeaders.put("newKey", "newValue");
        Assert.assertFalse(context.getHeaders().containsKey("newKey"));
    }

    /**
     * 验证消费后回调可获取消费处理异常。
     */
    @Test
    public void consumeHandleContextShouldPassExceptionToFinallyCall() {
        final Exception[] observedException = new Exception[1];
        IllegalStateException failure = new IllegalStateException("consume failed");

        ConsumeHandleContext.DEFAULT()
                .addFinallyCall(exception -> observedException[0] = exception)
                .executeFinallyCall(failure);

        Assert.assertSame(failure, observedException[0]);
    }

    /**
     * 验证回放请求参数支持链式设置并对时间字段做防御性拷贝。
     */
    @Test
    public void messageReplayRequestShouldSupportChainedSettersAndDefensiveDateCopy() {
        Date startTime = new Date(1000L);
        Date endTime = new Date(2000L);

        MessageReplayRequest defaultRequest = new MessageReplayRequest();
        Assert.assertTrue(defaultRequest.isIncludeHistory());

        MessageReplayRequest request = new MessageReplayRequest()
                .setMqType(MqType.KAFKA)
                .setStartTime(startTime)
                .setEndTime(endTime)
                .setDestination("order.topic")
                .setRoute("order.key")
                .setProducerCode("order-producer")
                .setIncludeHistory(false);

        startTime.setTime(9000L);
        endTime.setTime(9999L);

        Assert.assertEquals(MqType.KAFKA, request.getMqType());
        Assert.assertEquals(1000L, request.getStartTime().getTime());
        Assert.assertEquals(2000L, request.getEndTime().getTime());
        Assert.assertEquals("order.topic", request.getDestination());
        Assert.assertEquals("order.key", request.getRoute());
        Assert.assertEquals("order-producer", request.getProducerCode());
        Assert.assertFalse(request.isIncludeHistory());

        request.getStartTime().setTime(8888L);
        Assert.assertEquals(1000L, request.getStartTime().getTime());
    }

    /**
     * 验证发送器接口上的回放方法必须为非 default 抽象方法。
     *
     * @throws Exception 反射读取接口方法失败
     */
    @Test
    public void replayMethodsShouldNotBeDefault() throws Exception {
        Method simpleReplay = TransactionalMessageSender.class.getMethod("replay",
                MqType.class, Date.class, Date.class);
        Method filteredReplay = TransactionalMessageSender.class.getMethod("replay", MessageReplayRequest.class);

        Assert.assertFalse(simpleReplay.isDefault());
        Assert.assertFalse(filteredReplay.isDefault());
    }
}
