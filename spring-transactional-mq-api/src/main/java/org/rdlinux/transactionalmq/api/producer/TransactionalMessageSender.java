package org.rdlinux.transactionalmq.api.producer;

import org.rdlinux.transactionalmq.api.model.ConsumeContext;
import org.rdlinux.transactionalmq.api.model.MessageReplayRequest;
import org.rdlinux.transactionalmq.api.model.TransactionalMessage;
import org.rdlinux.transactionalmq.common.enums.MqType;

import java.time.Duration;
import java.util.Date;

/**
 * 事务消息发送器
 */
public interface TransactionalMessageSender {

    /**
     * 发送事务消息
     *
     * @param mqType  MQ 类型
     * @param message 事务消息
     * @param <T>     消息负载类型
     * @return 消息 id
     */
    <T> String send(MqType mqType, TransactionalMessage<T> message);

    /**
     * 延迟一段时间后发送事务消息
     *
     * <p>延迟从调用该方法时开始计算，消息最早在指定时间后派发；实际派发时间受后台调度周期影响</p>
     *
     * @param mqType  MQ 类型
     * @param message 事务消息
     * @param delay   延迟时长，必须至少为 1 毫秒
     * @param <T>     消息负载类型
     * @return 消息 id
     * @throws UnsupportedOperationException 发送器未实现延迟发送时抛出
     */
    default <T> String sendAfter(MqType mqType, TransactionalMessage<T> message, Duration delay) {
        throw new UnsupportedOperationException("delayed message sending is not supported");
    }

    /**
     * 基于父消息链路信息发送新的事务消息
     *
     * <p>该方法只续接链路字段，不会复制父消息的业务内容调用方应自行构造新的
     * {@link TransactionalMessage}，框架会根据父上下文自动补齐 {@code parentId} 和
     * {@code rootId}</p>
     *
     * @param mqType        MQ 类型
     * @param message       新的事务消息
     * @param parentContext 父消息消费上下文
     * @param <T>           消息负载类型
     * @return 新消息 id
     */
    <T> String sendWithParent(MqType mqType, TransactionalMessage<T> message, ConsumeContext parentContext);

    /**
     * 基于父消息链路信息延迟发送新的事务消息
     *
     * <p>该方法只续接链路字段，不会复制父消息的业务内容调用方应自行构造新的
     * {@link TransactionalMessage}，框架会根据父上下文自动补齐 {@code parentId} 和
     * {@code rootId}。延迟从调用该方法时开始计算，实际派发时间受后台调度周期影响</p>
     *
     * @param mqType        MQ 类型
     * @param message       新的事务消息
     * @param parentContext 父消息消费上下文
     * @param delay         延迟时长，必须至少为 1 毫秒
     * @param <T>           消息负载类型
     * @return 新消息 id
     * @throws UnsupportedOperationException 发送器未实现延迟发送时抛出
     */
    default <T> String sendWithParentAfter(MqType mqType, TransactionalMessage<T> message,
                                           ConsumeContext parentContext, Duration delay) {
        throw new UnsupportedOperationException("delayed message sending is not supported");
    }

    /**
     * 回放指定时间段内已发送的事务消息
     *
     * <p>调用方必须先开启事务（{@code Propagation.MANDATORY}，无事务调用将抛出异常）。默认同时覆盖
     * 主表 {@code TXN_MESSAGE} 与历史表 {@code TXN_MESSAGE_HISTORY} 中状态为 {@code SUCCESS} 的消息
     * （严格排除 {@code DEAD} 死信），重置为待派发状态或回迁主表后随外层事务提交，并在事务提交后
     * 唤醒后台异步派发线程，同时保留原消息标识以维持消费端幂等</p>
     *
     * @param mqType    MQ 类型
     * @param startTime 回放起始时间（包含）
     * @param endTime   回放结束时间（包含）
     * @return 本次重置为待派发状态的消息条数
     */
    long replay(MqType mqType, Date startTime, Date endTime);

    /**
     * 按过滤条件回放指定时间段内已发送的事务消息
     *
     * <p>调用方必须先开启事务（{@code Propagation.MANDATORY}，无事务调用将抛出异常）。默认同时覆盖
     * 主表 {@code TXN_MESSAGE} 与历史表 {@code TXN_MESSAGE_HISTORY} 中状态为 {@code SUCCESS} 的消息
     * （严格排除 {@code DEAD} 死信），并在指定 MQ 类型和时间范围基础上支持按 {@code destination}、
     * {@code route}、{@code producerCode} 缩小回放范围；若需跳过历史表仅回放主表，可调用
     * {@link MessageReplayRequest#setIncludeHistory(boolean) setIncludeHistory(false)}。状态重置与历史
     * 回迁随外层事务统一提交，并在事务提交后唤醒后台派发线程</p>
     *
     * @param request 回放请求参数
     * @return 本次重置为待派发状态的消息条数
     */
    long replay(MessageReplayRequest request);
}
