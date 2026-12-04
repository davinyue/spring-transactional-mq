# spring-transactional-mq

`spring-transactional-mq` 是一个面向 Spring Boot 的事务消息组件。业务侧先把消息写入数据库，再由后台派发线程异步投递到
MQ；消费侧在执行业务逻辑前记录消费记录，通过数据库唯一约束实现幂等控制。

它更适合“本地事务成功后，再可靠地把事件投递到 MQ”这类场景，例如订单创建、支付完成、库存变更后的异步通知。

## 适用场景

- 业务数据和消息投递需要先后有序，要求先落本地事务，再异步发 MQ
- 可以接受 MQ 层可能重复投递到消费端
- 接受由框架消费记录表拦截重复消息，避免重复进入业务消费逻辑
- 使用 Spring Boot 2.7.x，且当前存储实现采用 `ez-mybatis`

## 不适用场景

- 需要 exactly-once 语义
- 不希望引入数据库表做消息暂存、发送日志和消费去重
- 不使用 Spring Boot，或者不准备接入 `ez-mybatis`

## 当前支持

### MQ 支持

- RabbitMQ
- Kafka

### 存储支持

- 当前仓储实现为 `ez-mybatis`
- 建表 SQL 提供 `MySQL`、`Oracle`、`DM`、`PostgreSQL`、`GaussDB`、`SQL Server`

### 运行特性

- 支持多 MQ 生产路由，发送时按 `MqType` 选择具体适配器
- 消费者按 `getSupportMqType()` 自动归属到对应 MQ 注册器
- starter 内置后台派发线程
- starter 内置成功消息清理任务和消费记录清理任务

## 模块说明

| 模块                                            | 说明                           |
|-----------------------------------------------|------------------------------|
| `spring-transactional-mq-common`              | 公共枚举、基础实体、ID 生成器             |
| `spring-transactional-mq-api`                 | 对业务暴露的消息模型、生产/消费接口、序列化接口     |
| `spring-transactional-mq-core`                | 消息发布、消息派发、生产路由、消费幂等、清理服务     |
| `spring-transactional-mq-store-ezmybatis`     | 基于 `ez-mybatis` 的仓储实现和建表 SQL |
| `spring-transactional-mq-rabbitmq`            | RabbitMQ 生产者适配器、消费者自动注册与监听处理 |
| `spring-transactional-mq-kafka`               | Kafka 生产者适配器、消费者自动注册与监听处理    |
| `spring-transactional-mq-spring-boot-starter` | Spring Boot 自动装配入口           |
| `spring-transactional-mq-demo`                | demo 工程与真实环境链路测试示例           |

## 快速接入

### 1. 引入依赖

业务项目至少需要引入 starter 和你要使用的 MQ 模块。

RabbitMQ 场景：

```xml

<dependency>
    <groupId>org.rdlinux</groupId>
    <artifactId>spring-transactional-mq-spring-boot-starter</artifactId>
    <version>0.0.9</version>
</dependency>
<dependency>
<groupId>org.rdlinux</groupId>
<artifactId>spring-transactional-mq-rabbitmq</artifactId>
<version>0.0.9</version>
</dependency>
```

Kafka 场景：

```xml

<dependency>
    <groupId>org.rdlinux</groupId>
    <artifactId>spring-transactional-mq-spring-boot-starter</artifactId>
    <version>0.0.9</version>
</dependency>
<dependency>
<groupId>org.rdlinux</groupId>
<artifactId>spring-transactional-mq-kafka</artifactId>
<version>0.0.9</version>
</dependency>
```

说明：

- `spring-transactional-mq-spring-boot-starter` 中对 RabbitMQ/Kafka 模块使用的是 `optional` 依赖，业务项目需要显式引入
- 如果要发 RabbitMQ，需要正常配置 `spring.rabbitmq.*`
- 如果要发 Kafka，需要正常配置 `spring.kafka.*`
- 当前仓储实现依赖 `EzDao`，因此业务项目需要正常接入 `ez-mybatis`

### 2. starter 自动执行 Flyway 数据库迁移

starter 内置 Flyway 依赖。开启 `transactionalmq.auto-init-schema` 后，starter 会在应用启动时内部创建事务消息专用 Flyway
并执行未完成的迁移；迁移失败会阻止应用启动，不再吞掉异常。该 Flyway 不注册为 Spring Bean，因此不会覆盖业务工程自己的
Flyway。关闭时不会执行事务消息迁移。

迁移脚本位于 `spring-transactional-mq-store-ezmybatis/src/main/resources/transactionalmq/db/migration`，不使用 Spring
Boot 默认的 `classpath:db/migration`：

| 数据库        | Flyway location                                     |
|------------|-----------------------------------------------------|
| MySQL      | `classpath:transactionalmq/db/migration/mysql`      |
| Oracle     | `classpath:transactionalmq/db/migration/oracle`     |
| DM         | `classpath:transactionalmq/db/migration/dm`         |
| PostgreSQL | `classpath:transactionalmq/db/migration/postgresql` |
| GaussDB    | `classpath:transactionalmq/db/migration/gaussdb`    |
| SQL Server | `classpath:transactionalmq/db/migration/sqlserver`  |

每个目录使用相同的不可变版本序列：

- `V1__init.sql`：事务消息表初始结构。
- `V2__consume_retry.sql`：消费重试字段、数据回填及唯一键。
- `V3__message_history_replay_index.sql`：`TXN_MESSAGE_HISTORY` 历史表回放时间索引 `(message_status, update_time, id)`。
- `V4__message_send_order.sql`：主表与历史表增加成功投递顺序值 `send_order`，存量记录默认填入 `0`；相关时间列调整为毫秒精度，并重建包含 `send_order` 的派发索引。

starter 使用 `ez-mybatis` 识别当前数据库类型，并自动选择表中的唯一一个 location；业务工程无需额外配置
`spring.flyway.locations`。自动初始化默认关闭，启用 Oracle 示例：

```yaml
transactionalmq:
  auto-init-schema: true
```

事务消息使用独立历史表 `txn_mq_flyway_schema_history`，可通过 `schema-history-table` 修改。空库会按 V1 至 V4
顺序创建到最新结构。非空数据库使用独立迁移历史表前，需将 `schema-baseline-version` 设为已应用的最高版本。事务消息表尚未创建时使用 `"0"`。
关闭自动初始化的应用需在升级前手动执行尚未应用的脚本，包括 V4。V4 将主表和历史表的回放、派发时间列统一到毫秒精度，已有亚毫秒数据会按数据库规则舍入，并重建相关索引。大表执行时可能锁表或重建数据，建议安排维护窗口。

核心表如下：

| 表名                             | 说明             |
|--------------------------------|----------------|
| `TXN_MESSAGE`                  | 事务消息主表，保存待派发消息 |
| `TXN_MESSAGE_HISTORY`          | 成功消息及消费死信历史表   |
| `TXN_MESSAGE_SEND_LOG`         | 发送日志表          |
| `TXN_CONSUMED_MESSAGE`         | 在线消费去重表        |
| `TXN_CONSUMED_MESSAGE_HISTORY` | 消费记录历史表        |

### 3. 配置参数

最小配置示例：

```yaml
transactionalmq:
  enabled: true
  auto-init-schema: false
  # 存量库按实际结构选择 0 至 4；空库无需配置
  # schema-baseline-version: "3"
  # schema-history-table: txn_mq_flyway_schema_history
  dispatch-batch-size: 100
  # 派发线程最大空闲等待时间及跨实例状态重查间隔
  dispatch-idle-sleep-millis: 30000
  success-message-retention-days: 7
  consume-record-retention-days: 7
  success-message-cleanup-batch-size: 500
  success-message-cleanup-cron: "0 30 2 * * ?"
  consume-record-cleanup-batch-size: 500
  consume-record-cleanup-cron: "0 0 3 * * ?"

ez-mybatis:
  db-type: ORACLE
```

RabbitMQ 额外配置示例：

```yaml
spring:
  rabbitmq:
    host: localhost
    port: 5672
    username: guest
    password: guest
    virtual-host: /
```

Kafka 额外配置示例：

```yaml
spring:
  kafka:
    bootstrap-servers: localhost:9092
    producer:
      key-serializer: org.apache.kafka.common.serialization.StringSerializer
      value-serializer: org.apache.kafka.common.serialization.ByteArraySerializer
    consumer:
      key-deserializer: org.apache.kafka.common.serialization.StringDeserializer
      value-deserializer: org.apache.kafka.common.serialization.ByteArrayDeserializer
      group-id: demo-group
```

## 自动装配说明

当 `transactionalmq.enabled=true` 时，starter 会按条件自动装配：

- `MessagePublishService`
- `MessageDispatchService`
- `TransactionalMessageDispatchScheduler`
- `ConsumeIdempotentService`
- `TransactionalMessageCleanupService`
- `ConsumedMessageCleanupService`
- RabbitMQ 或 Kafka 的生产者适配器
- RabbitMQ 或 Kafka 的消费者自动注册器

判断条件大致如下：

- 有 `EzDao` 时装配默认仓储实现
- 存在 `DataSource` 和 `EzDao` 且开启 `transactionalmq.auto-init-schema` 时，注册事务消息 Flyway 迁移执行器
- 有 RabbitMQ 相关类和连接工厂时装配 RabbitMQ 发送与消费
- 有 Kafka 相关类和消费者工厂时装配 Kafka 发送与消费

## 数据库迁移说明

- starter 内部创建的事务消息 Flyway 使用 `classpath:transactionalmq/db/migration/<数据库>` 和独立历史表
  `txn_mq_flyway_schema_history`，不会注册为 Spring `Flyway` Bean，也不会读取 `spring.flyway.*`。
- starter 在业务工程没有显式配置 `spring.flyway.enabled` 时，默认关闭 Spring Boot 的 Flyway 自动配置，避免仅引入 starter
  就启动一条空的默认迁移链。业务工程自身使用 Flyway 时，设置 `spring.flyway.enabled=true`，并按原有方式配置
  `spring.flyway.locations`、默认历史表等；两条迁移链可同时运行。
- 业务工程仍需要正常接入 `ez-mybatis`，使容器中存在 `EzDao`。
- `transactionalmq.auto-init-schema` 默认值为 `false`；开启后应确保当前数据库可被所使用 Flyway 版本识别。
- 多数据库场景下，starter 仅使用当前数据源对应的一个 migration location，不会同时加载不同方言的目录。
- 当前 Spring Boot 2.7 管理的 Flyway 8.5.13 核心包不包含达梦适配器；使用 DM 时需要在应用中额外提供与该 Flyway 版本兼容的达梦
  Flyway 扩展及 JDBC 驱动。
- starter 已内置 `org.rdlinux:flyway-gaussdb` 适配器（基于 Flyway 8.5.13 SPI），配合 `ez-mybatis 1.1.3.RS` 的 `DbType.GAUSSDB` 与华为商用 GaussDB 驱动（`jdbc:gaussdb:` / `com.huawei.gaussdb.jdbc.Driver`）可直接支持集中式（主备版）GaussDB 自动迁移（分布式 GaussDB 暂不支持）。若非 GaussDB 业务工程自行将 `flyway-core` 升级到 9/10+，请按需在 Maven 依赖中排除 `org.rdlinux:flyway-gaussdb`。
- 已发布的迁移脚本不可修改；后续结构变更必须新增更高版本的脚本。

## 发送消息

业务侧统一通过 `MessagePublishService` 发送。

RabbitMQ 示例：

```java

@Service
public class OrderEventPublisher {

    private final MessagePublishService messagePublishService;

    public OrderEventPublisher(MessagePublishService messagePublishService) {
        this.messagePublishService = messagePublishService;
    }

    public String publishOrderCreated(String orderId) {
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("orderId", orderId);
        payload.put("event", "ORDER_CREATED");

        TransactionalMessage<Map<String, Object>> message =
                new TransactionalMessage<Map<String, Object>>()
                        .setMessageKey(orderId)
                        .setProducerCode("order-service")
                        .setDestination("order.exchange")
                        .setRoute("order.created")
                        .setBizKey(orderId)
                        .setPayload(payload);

        return this.messagePublishService.send(MqType.RABBITMQ, message);
    }
}
```

Kafka 示例：

```java
public String publishUserCreated(String userId) {
    TransactionalMessage<String> message = new TransactionalMessage<String>()
            .setMessageKey(userId)
            .setProducerCode("user-service")
            .setDestination("user.created.topic")
            .setRoute(userId)
            .setBizKey(userId)
            .setPayload("{\"userId\":\"" + userId + "\"}");

    return this.messagePublishService.send(MqType.KAFKA, message);
}
```

说明：

- `send` 负责把消息写入事务消息表，不是同步直发 MQ
- 真正投递由后台派发线程完成
- 如果当前 `MqType` 没有对应适配器，会抛出 `unsupported mqType`

### 延迟发送

使用 `sendAfter` 延迟发送；延迟从调用方法时开始计算，必须至少为 1 毫秒。带父消息链路时使用 `sendWithParentAfter`：

```java
String messageId = messagePublishService.sendAfter(
        MqType.RABBITMQ, message, Duration.ofMinutes(5));

String childMessageId = messagePublishService.sendWithParentAfter(
        MqType.RABBITMQ, childMessage, parentContext, Duration.ofSeconds(30));
```

延迟消息和普通事务消息一样先写入事务消息表，并在业务事务提交后等待派发。计划时间是最早派发时间，不保证 MQ
在该时刻精确收到消息；派发积压、发送失败重试和调度开销都可能使实际投递更晚。

`dispatch-idle-sleep-millis` 默认是 30000
毫秒，表示派发线程一次空闲等待的最大时长和跨实例状态重查间隔。线程已查到下一条消息的计划时间时，会按剩余延迟等待，但最多等待该配置时长；没有未来消息时，也会在该间隔后重新查询。本实例提交新消息后会立即唤醒本实例的派发线程。该配置不是端到端投递时延保证。

### 消息回放

当 MQ 服务异常宕机或队列故障导致已投递的消息丢失时，可通过 `TransactionalMessageSender`（默认实现为 `MessagePublishService`）在事务内按时间段回放已发送消息：

```java
// 需在事务上下文中调用（Propagation.MANDATORY）；默认同时回放主表和历史表中的 SUCCESS 消息
long count = messagePublishService.replay(MqType.RABBITMQ, startTime, endTime);

// 按 destination / route / producerCode 进一步缩小回放范围，并可按需关闭历史表回放
MessageReplayRequest request = new MessageReplayRequest()
        .setMqType(MqType.KAFKA)
        .setStartTime(startTime)
        .setEndTime(endTime)
        .setDestination("order.created.topic")
        .setRoute("order-1001")
        .setProducerCode("order-service")
        .setIncludeHistory(true);
long filteredCount = messagePublishService.replay(request);
```

说明：

- **事务约束（`Propagation.MANDATORY`）**：调用方必须先开启事务，无事务直接调用将抛出 `IllegalTransactionStateException`；主表重置与历史表回迁跟随外层事务原子提交或回滚，仅当事务成功提交且累计回放条数大于 0 时通过 `afterCommit` 钩子唤醒本地后台派发线程
- **设计目的与幂等语义**：消息回放用于补发因 MQ 故障丢失的消息，不会破坏消费端幂等语义。回放保留原消息的 `id` 和 `originalMessageId`，已成功消费过的消费者仍会被消费记录表拦截，只有漏消费的消息才会执行业务消费逻辑
- **回放范围**：按 `update_time` 闭区间匹配指定 `MqType` 下状态为 `SUCCESS` 的消息（包含该时间段内派发的延迟消息与消费退避重试消息）；默认 `includeHistory = true` 时会在主表回放完成后继续扫描 `TXN_MESSAGE_HISTORY` 历史表中的 `SUCCESS` 记录（严格排除消费停止重试的 `DEAD` 死信记录），可通过 `MessageReplayRequest#setIncludeHistory(false)` 仅扫描主表
- **执行机制**：先主表、再历史表按 `(update_time, id)` 分批查询。主表每批最多 500 个 ID，通过 `id IN (...)` 且状态为 `SUCCESS` 时重置为 `INIT`、刷新 `update_time` 并清空派发锁字段。历史表每批最多 200 个 ID，通过 `id IN (...)` 且状态为 `SUCCESS` 时在 `NESTED` 保存点内删除历史并写入主表；部分删除或唯一键冲突时回滚该批，再逐条回迁。历史查询会跳过主表已有相同主键或 `(original_message_id, retry_count)` 的记录。返回值为实际重置和回迁的总条数。
- **并发回放**：候选查询和 ID 更新之间若消息已被另一轮回放重新派发，当前操作可能再次回放该 ID。消费端幂等记录用于拦截重复消费。
- **投递顺序**：派发线程在 MQ 适配器返回成功时记录发送时间及 `send_order`。主表重置和历史表回迁将这次发送时间保留为 `next_dispatch_time`，派发线程按 `next_dispatch_time ASC, send_order ASC, id ASC` 排序。同一数据库时间戳内，V4 升级后发送的消息按同一派发实例内的投递顺序回放，升级前的记录相互之间按主键排序。多实例派发、发送失败重试和跨分区消费仍可能重排。
- **Kafka 路由过滤**：`route` 匹配存储的原始 Kafka 消息键，包括空格，传入 `null` 时省略该条件。topic 和消息键均区分大小写。
- **参数约束**：`mqType` 必须已配置对应生产者适配器，`startTime` 和 `endTime` 不能为空且 `startTime <= endTime`；若 `endTime` 晚于回放开始时间，框架会自动将其截断至回放开始时刻，避免刚重发成功的消息再次落入本次扫描窗口
- **并发归档与隔离级别提示**：在 MySQL InnoDB 默认 `REPEATABLE READ` 隔离级别下，若回放与定时归档并发执行，阶段一固定快照后可能错过归档任务随后提交到历史表的记录；建议在存在并发归档窗口的回放场景使用 `READ COMMITTED` 或避开定时归档窗口执行

### destination / route 约定

RabbitMQ：

- 推荐写法：`destination=exchange`，`route=routingKey`
- 兼容写法：`destination=exchange:routingKey`
- 如果 `destination` 不含 `:` 且没有 `route`，会按默认 exchange + `destination` 作为 routingKey 发送

Kafka：

- `destination` 表示 topic
- `route` 会作为 Kafka record key

## 消费消息

业务消费者实现 `TransactionalMessageConsumer<T>` 即可，starter 会自动扫描并按 `getSupportMqType()` 注册到对应 MQ。

RabbitMQ 消费者示例：

```java

@Component
public class OrderCreatedConsumer implements TransactionalMessageConsumer<Map<String, Object>> {

    @Override
    public String getQueueName() {
        return "order.created.queue";
    }

    @Override
    public MqType getSupportMqType() {
        return MqType.RABBITMQ;
    }

    @Override
    public String consumerCode() {
        return "order-created-consumer";
    }

    @Override
    public void consume(ConsumeContext context, ConsumeHandleContext handleContext,
                        Map<String, Object> payload) {
        // 处理业务逻辑
    }
}
```

Kafka 消费者示例：

```java

@Component
public class UserCreatedConsumer implements TransactionalMessageConsumer<String> {

    @Override
    public String getQueueName() {
        return "user.created.topic";
    }

    @Override
    public MqType getSupportMqType() {
        return MqType.KAFKA;
    }

    @Override
    public String consumerCode() {
        return "user-created-consumer";
    }

    @Override
    public void consume(ConsumeContext context, ConsumeHandleContext handleContext, String payload) {
    }
}
```

说明：

- `getQueueName()` 表示 RabbitMQ 的队列名，或 Kafka 的 topic 名
- `getSupportMqType()` 用于声明该消费者属于哪个 MQ
- `beforeTransaction(...)` 在消费幂等记录和业务事务开启前执行，适合放置明确需要事务外语义的预处理逻辑
- 进入消费事务后，框架会先记录消费记录，重复消息会被幂等逻辑拦截
- `beforeTransaction(...)` 位于幂等判断之前，不能保证消费只触发一次；重复投递、重试或消息回放后再次投递时都可能再次执行，逻辑应具备幂等或可重复执行能力
- 消费逻辑运行在事务中，可通过 `ConsumeHandleContext` 控制提交或回滚
- 消费者抛出异常时，默认使用 `ConsumeRetryPolicy.nativeNack()` 通过 MQ 原生机制重试

### 消费失败退避重试

消费者可覆盖 `getConsumeRetryPolicy()`，为当前消费者单独声明重试策略。例如首次失败后依次等待 2、4、8、16、32 分钟和 1、2、4 小时：

```java

@Override
public ConsumeRetryPolicy getConsumeRetryPolicy() {
    return ConsumeRetryPolicy.customDelays(
            Duration.ofMinutes(2),
            Duration.ofMinutes(4),
            Duration.ofMinutes(8),
            Duration.ofMinutes(16),
            Duration.ofMinutes(32),
            Duration.ofHours(1),
            Duration.ofHours(2),
            Duration.ofHours(4));
}
```

消费方法抛出异常，或通过处理上下文要求回滚且不提前确认 MQ 消息时，会进入上述重试策略：

```java

@Override
public void consume(ConsumeContext context, ConsumeHandleContext handleContext,
                    OrderCreatedMessage payload) {
    if (!orderService.create(payload)) {
        handleContext.setRollBack(true)
                .setRollBackAck(false);
    }
}
```

`ConsumeContext#getRetryCount()` 表示当前消息已经执行过的消费重试次数：原始消息为 `0`，第一次重试消息为 `1`
。策略根据该值选择下一段等待时间，业务代码不需要自行累加。

也可以使用以下预置策略：

- `ConsumeRetryPolicy.nativeNack()`：使用 Kafka nack 或 RabbitMQ requeue 进行原生重试，消费者接口默认使用该策略
- `ConsumeRetryPolicy.fixedDelay(5, Duration.ofMinutes(1))`：最多重试 5 次，每次间隔 1 分钟
- `ConsumeRetryPolicy.fixedDelayForever(Duration.ofMinutes(1))`：每分钟重试一次，不限制次数
- `ConsumeRetryPolicy.noRetry()`：不重试，需要消费者显式配置

自定义间隔的数量就是总重试次数，间隔不要求递增。业务失败后，框架先回滚业务事务，再用独立事务将下一轮消息保存到 `TXN_MESSAGE`
，通过 `next_dispatch_time` 延迟派发；保存成功后才确认当前 MQ 消息，不会长时间占用消费线程。

当策略返回停止重试时，框架不会在 `TXN_MESSAGE` 创建 `DEAD` 记录，而是直接在独立事务中写入 `TXN_MESSAGE_HISTORY`。死信历史保留
`original_message_id`、`retry_count`、`consumer_code` 和 `last_error`，并通过 `(original_message_id, retry_count)` 唯一键避免
ACK 或 offset 提交失败造成重复归档。死信历史写入成功或已经存在后，框架才确认当前 MQ 消息。

context 或 payload 无法解析时不会盲目重建消息，而是使用 MQ 原生 nack/requeue。当前组件尚未提供死信报警和人工重放接口，业务系统需要监控历史表中的
`message_status = 5`（`MessageStatus.DEAD`）记录并建立相应处置流程。

## 消息链路能力

- 每条消息都有唯一 `id`
- 支持 `parentId` / `rootId`，便于追踪消息派生链路
- 可以通过 `sendWithParent` 基于当前消费上下文继续发送下游消息

示例：

```java
String childId = messagePublishService.sendWithParent(MqType.RABBITMQ, childMessage, parentContext);
```

## 投递语义

当前实现不是 exactly-once。更准确地说，生产到 MQ 的链路可能出现重复投递：

- 消息先落库，再异步派发
- 多实例场景通过数据库抢占减少重复派发
- 但如果消息已发到 MQ、数据库状态还未来得及更新时实例宕机，仍可能重复投递

消费侧在调用业务消费者前，会先向消费记录表写入记录；如果发现相同消息已经消费过，框架会直接确认消息，不再调用业务系统的消费逻辑。因此业务消费逻辑通常不会因为同一条消息的重复到达而重复执行。

首次投递时 `originalMessageId` 与 `messageId` 相同；每轮重试都会生成新的 `messageId`，同时保持 `originalMessageId`
不变。消费记录以 `originalMessageId` 作为主键，所以一次原始消息的所有重试仍共享同一个幂等边界。不同业务系统使用各自独立的消费记录表，
`consumerCode` 只用于审计，不参与幂等键。

消费侧在首次消费时会在 `NESTED` 保存点内同步双写 `TXN_CONSUMED_MESSAGE`（在线主表）与 `TXN_CONSUMED_MESSAGE_HISTORY`（历史表）；后台清理任务仅清理在线主表中的过期记录，不会删除历史表。当旧消息再次投递或被回放时，双写任一表触发主键或唯一键冲突都会回滚保存点，并由框架同时核验主表和历史表以拦截重复消费。需要注意的是，这套语义仍以 `TXN_CONSUMED_MESSAGE_HISTORY` 未被外部人工清理且消费者 `consumerCode` 保持稳定为前提；业务侧若对极端场景敏感，仍建议基于业务唯一键做最终保护。

## 业务接入建议

- `messageKey` 建议使用业务唯一键，方便排查和追踪
- `producerCode`、`consumerCode` 建议保持稳定，便于日志和消费记录定位
- `payload` 建议使用结构明确的 JSON 对象
- 首次接入时优先选择单一 MQ，跑通发送、消费、清理链路后再扩展多 MQ

## 本地验证

运行核心测试：

```bash
mvn test
```

运行 demo 测试：

```bash
mvn -pl spring-transactional-mq-demo -am test
```

运行真实 RabbitMQ/Oracle 链路测试：

```bash
mvn -pl spring-transactional-mq-demo -am \
  -Dtest=TransactionalMqRealSendConsumeTest \
  -DrealMqTest=true \
  -Dsurefire.failIfNoSpecifiedTests=false \
  test
```

## 当前限制

- 当前仓储实现仅提供 `ez-mybatis`
- 生产到 MQ 的链路不是 exactly-once，MQ 发送成功但数据库状态更新失败时，后续仍可能发生重复投递
- 消费侧通过 `TXN_CONSUMED_MESSAGE` 与 `TXN_CONSUMED_MESSAGE_HISTORY` 双写实现重复消息拦截，框架清理任务仅清理在线主表；但若外部人工删除了历史表记录，框架将无法继续拦截对应旧消息
- README 主要面向业务接入，不覆盖完整源码设计细节
