package org.rdlinux.transactionalmq.store.ezmybatis.entity;

import java.util.Date;

import javax.persistence.Table;

import org.apache.ibatis.type.EnumOrdinalTypeHandler;
import org.rdlinux.ezmybatis.annotation.TypeHandler;
import org.rdlinux.transactionalmq.common.entity.BaseEntity;
import org.rdlinux.transactionalmq.common.enums.MessageStatus;
import org.rdlinux.transactionalmq.common.enums.MqType;

import lombok.Getter;
import lombok.Setter;
import lombok.experimental.Accessors;
import lombok.experimental.FieldNameConstants;

/**
 * 事务消息表实体
 */
@Getter
@Setter
@Accessors(chain = true)
@FieldNameConstants
@Table(name = "TXN_MESSAGE")
public class TransactionalMessageEntity extends BaseEntity<TransactionalMessageEntity> {

    /**
     * 消息键
     */
    private String messageKey;
    /**
     * 生产者编码
     */
    private String producerCode;
    /**
     * MQ 类型
     */
    @TypeHandler(EnumOrdinalTypeHandler.class)
    private MqType mqType;
    /**
     * 目标
     */
    private String destination;
    /**
     * 路由信息
     */
    private String route;
    /**
     * 分片键
     */
    private String shardingKey;
    /**
     * 消息体文本
     */
    private String payloadText;
    /**
     * 消息头 JSON
     */
    private String headersJson;
    /**
     * 业务键
     */
    private String bizKey;
    /**
     * 消息状态
     */
    @TypeHandler(EnumOrdinalTypeHandler.class)
    private MessageStatus messageStatus;
    /**
     * 下次派发时间
     */
    private Date nextDispatchTime;
    /**
     * 最近一次成功投递的顺序值，历史存量消息默认为 0
     */
    private String sendOrder;
    /**
     * 原始消息 id
     */
    private String originalMessageId;
    /**
     * 已执行的消费重试次数
     */
    private Integer retryCount;
    /**
     * 消费者编码
     */
    private String consumerCode;
    /**
     * 最后消费失败信息
     */
    private String lastError;
    /**
     * 父消息 id
     */
    private String parentId;
    /**
     * 根消息 id
     */
    private String rootId;
    /**
     * 派发实例标识
     */
    private String dispatchOwner;
    /**
     * 派发令牌
     */
    private String dispatchToken;
    /**
     * 派发租约过期时间
     */
    private Date dispatchExpireTime;
}
