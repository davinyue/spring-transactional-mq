package org.rdlinux.transactionalmq.api.model;

import org.rdlinux.transactionalmq.common.enums.MqType;

import java.util.Date;

/**
 * 事务消息回放请求参数
 */
public class MessageReplayRequest {

    /**
     * MQ 类型
     */
    private MqType mqType;
    /**
     * 回放起始时间（包含）
     */
    private Date startTime;
    /**
     * 回放结束时间（包含）
     */
    private Date endTime;
    /**
     * 可选目标过滤（如 RabbitMQ exchange/queue 或 Kafka topic）
     */
    private String destination;
    /**
     * 可选路由过滤（如 RabbitMQ routingKey 或 Kafka record key）
     */
    private String route;
    /**
     * 可选生产者编码过滤
     */
    private String producerCode;
    /**
     * 是否包含已归档到历史表的消息，默认包含
     */
    private boolean includeHistory = true;

    /**
     * 获取 MQ 类型
     *
     * @return MQ 类型
     */
    public MqType getMqType() {
        return this.mqType;
    }

    /**
     * 设置 MQ 类型
     *
     * @param mqType MQ 类型
     * @return 当前请求对象
     */
    public MessageReplayRequest setMqType(MqType mqType) {
        this.mqType = mqType;
        return this;
    }

    /**
     * 获取回放起始时间
     *
     * @return 回放起始时间副本
     */
    public Date getStartTime() {
        return this.startTime == null ? null : new Date(this.startTime.getTime());
    }

    /**
     * 设置回放起始时间
     *
     * @param startTime 回放起始时间（包含）
     * @return 当前请求对象
     */
    public MessageReplayRequest setStartTime(Date startTime) {
        this.startTime = startTime == null ? null : new Date(startTime.getTime());
        return this;
    }

    /**
     * 获取回放结束时间
     *
     * @return 回放结束时间副本
     */
    public Date getEndTime() {
        return this.endTime == null ? null : new Date(this.endTime.getTime());
    }

    /**
     * 设置回放结束时间
     *
     * @param endTime 回放结束时间（包含）
     * @return 当前请求对象
     */
    public MessageReplayRequest setEndTime(Date endTime) {
        this.endTime = endTime == null ? null : new Date(endTime.getTime());
        return this;
    }

    /**
     * 获取目标过滤条件
     *
     * @return 目标过滤条件
     */
    public String getDestination() {
        return this.destination;
    }

    /**
     * 设置目标过滤条件
     *
     * @param destination 目标过滤条件
     * @return 当前请求对象
     */
    public MessageReplayRequest setDestination(String destination) {
        this.destination = destination;
        return this;
    }

    /**
     * 获取路由过滤条件
     *
     * @return 路由过滤条件
     */
    public String getRoute() {
        return this.route;
    }

    /**
     * 设置路由过滤条件，Kafka 按原始消息键匹配
     *
     * @param route 路由过滤条件，Kafka 中传入 null 表示省略此条件
     * @return 当前请求对象
     */
    public MessageReplayRequest setRoute(String route) {
        this.route = route;
        return this;
    }

    /**
     * 获取生产者编码过滤条件
     *
     * @return 生产者编码过滤条件
     */
    public String getProducerCode() {
        return this.producerCode;
    }

    /**
     * 设置生产者编码过滤条件
     *
     * @param producerCode 生产者编码过滤条件
     * @return 当前请求对象
     */
    public MessageReplayRequest setProducerCode(String producerCode) {
        this.producerCode = producerCode;
        return this;
    }

    /**
     * 获取是否包含历史表消息
     *
     * @return 是否包含已归档到历史表的消息
     */
    public boolean isIncludeHistory() {
        return this.includeHistory;
    }

    /**
     * 设置是否包含历史表消息
     *
     * @param includeHistory 是否包含已归档到历史表的消息
     * @return 当前请求对象
     */
    public MessageReplayRequest setIncludeHistory(boolean includeHistory) {
        this.includeHistory = includeHistory;
        return this;
    }
}
