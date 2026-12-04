package org.rdlinux.transactionalmq.starter.config;

import lombok.Getter;
import lombok.Setter;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.extensibility.Plugin;
import org.junit.Assert;
import org.junit.Test;
import org.rdlinux.ezmybatis.constant.DbType;
import org.rdlinux.ezmybatis.core.dao.EzDao;
import org.rdlinux.flyway.gaussdb.GaussDBDatabaseType;
import org.rdlinux.transactionalmq.api.serialize.MessagePayloadSerializer;
import org.rdlinux.transactionalmq.core.mq.MqProducerRouter;
import org.rdlinux.transactionalmq.core.serialize.LuavaJsonMessagePayloadSerializer;
import org.rdlinux.transactionalmq.core.service.ConsumedMessageCleanupService;
import org.rdlinux.transactionalmq.core.service.MessagePublishService;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.support.SpringFactoriesLoader;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.lang.reflect.Type;
import java.util.Objects;
import java.util.ServiceLoader;

import static org.mockito.Mockito.mock;

/**
 * starter 自动装配测试
 */
public class TransactionalMqAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TransactionalMqAutoConfiguration.class,
                    TransactionalMqRabbitAutoConfiguration.class,
                    TransactionalMqKafkaAutoConfiguration.class));

    @Test
    public void should_register_message_publish_service_when_enabled() {
        this.contextRunner
                .withPropertyValues(TransactionalMqProperties.PREFIX + ".enabled=true",
                        TransactionalMqProperties.PREFIX + ".dispatch-batch-size=23",
                        TransactionalMqProperties.PREFIX + ".consume-record-retention-days=8")
                .withBean(EzDao.class, () -> mock(EzDao.class))
                .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class))
                .run(context -> {
                    Assert.assertTrue(context.containsBean("messagePublishService"));
                    Assert.assertNotNull(context.getBean(MessagePublishService.class));
                    Assert.assertNotNull(context.getBean(MqProducerRouter.class));
                    Assert.assertTrue(context.containsBean("transactionalMessageRepository"));
                    Assert.assertTrue(context.containsBean("consumedMessageRepository"));
                    Assert.assertTrue(context.containsBean("messageSendLogRepository"));
                    Assert.assertTrue(context.containsBean("consumedMessageCleanupService"));
                    Assert.assertTrue(context.containsBean("consumedMessageCleanupScheduler"));
                    Assert.assertTrue(context.containsBean("transactionalMessageCleanupService"));
                    Assert.assertTrue(context.containsBean("transactionalMessageCleanupScheduler"));
                    Assert.assertNotNull(context.getBean(ConsumedMessageCleanupService.class));
                    TransactionalMqProperties properties = context.getBean(TransactionalMqProperties.class);
                    Assert.assertTrue(properties.isEnabled());
                    Assert.assertEquals(23, properties.getDispatchBatchSize());
                    Assert.assertEquals(8, properties.getConsumeRecordRetentionDays());
                });
    }

    @Test
    public void should_not_register_flyway_initializer_by_default() {
        this.contextRunner
                .withBean(EzDao.class, () -> mock(EzDao.class))
                .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class))
                .run(context -> {
                    TransactionalMqProperties properties = context.getBean(TransactionalMqProperties.class);
                    Assert.assertFalse(properties.isAutoInitSchema());
                    Assert.assertFalse(context.containsBean("transactionalMqFlywayInitializer"));
                });
    }

    @Test
    public void should_not_register_transactional_mq_flyway_bean() {
        Flyway flyway = mock(Flyway.class);
        this.contextRunner
                .withBean(EzDao.class, () -> mock(EzDao.class))
                .withBean("businessFlyway", Flyway.class, () -> flyway)
                .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class))
                .run(context -> {
                    Assert.assertSame(flyway, context.getBean("businessFlyway"));
                    Assert.assertFalse(context.containsBean("transactionalMqFlyway"));
                });
    }

    @Test
    public void resolveFlywayScriptLocationShouldMatchDatabaseType() {
        Assert.assertEquals("classpath:transactionalmq/db/migration/mysql",
                TransactionalMqFlywayInitializer.resolveScriptLocation(DbType.MYSQL));
        Assert.assertEquals("classpath:transactionalmq/db/migration/oracle",
                TransactionalMqFlywayInitializer.resolveScriptLocation(DbType.ORACLE));
        Assert.assertEquals("classpath:transactionalmq/db/migration/dm",
                TransactionalMqFlywayInitializer.resolveScriptLocation(DbType.DM));
        Assert.assertEquals("classpath:transactionalmq/db/migration/postgresql",
                TransactionalMqFlywayInitializer.resolveScriptLocation(DbType.POSTGRE_SQL));
        Assert.assertEquals("classpath:transactionalmq/db/migration/gaussdb",
                TransactionalMqFlywayInitializer.resolveScriptLocation(DbType.GAUSSDB));
        Assert.assertEquals("classpath:transactionalmq/db/migration/sqlserver",
                TransactionalMqFlywayInitializer.resolveScriptLocation(DbType.SQL_SERVER));
    }

    /**
     * 验证 Flyway SPI 可自动发现内置的 GaussDB 数据库适配器。
     */
    @Test
    public void flywaySpiShouldDiscoverGaussDbDatabaseType() {
        boolean found = false;
        for (Plugin plugin : ServiceLoader.load(Plugin.class)) {
            if (plugin instanceof GaussDBDatabaseType) {
                found = true;
                break;
            }
        }
        Assert.assertTrue("GaussDBDatabaseType must be registered via Flyway SPI", found);
    }

    @Test
    public void should_register_default_message_payload_serializer_and_round_trip_payload() {
        this.contextRunner
                .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class))
                .run(context -> {
                    MessagePayloadSerializer serializer = context.getBean(MessagePayloadSerializer.class);
                    Assert.assertTrue(serializer instanceof LuavaJsonMessagePayloadSerializer);
                    SamplePayload payload = new SamplePayload("demo", 3);
                    String serialized = serializer.serialize(payload);
                    SamplePayload deserialized = serializer.deserialize(serialized, SamplePayload.class);
                    Assert.assertEquals(payload, deserialized);
                });
    }

    @Test
    public void should_use_user_defined_message_payload_serializer_when_present() {
        this.contextRunner
                .withBean(MessagePayloadSerializer.class, CustomMessagePayloadSerializer::new)
                .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class))
                .run(context -> {
                    MessagePayloadSerializer serializer = context.getBean(MessagePayloadSerializer.class);
                    Assert.assertTrue(serializer instanceof CustomMessagePayloadSerializer);
                    Assert.assertEquals("custom:demo", serializer.serialize("demo"));
                    Assert.assertEquals(1, context.getBeansOfType(MessagePayloadSerializer.class).size());
                });
    }

    @Test
    public void should_not_register_auto_configuration_when_disabled() {
        this.contextRunner
                .withPropertyValues(TransactionalMqProperties.PREFIX + ".enabled=false")
                .withBean(EzDao.class, () -> mock(EzDao.class))
                .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class))
                .run(context -> {
                    Assert.assertFalse(context.containsBean("messagePublishService"));
                    Assert.assertFalse(context.containsBean("rabbitMqProducerAdapter"));
                    Assert.assertFalse(context.containsBean("transactionalMessageRepository"));
                    Assert.assertFalse(context.containsBean("transactionalMqStartupValidator"));
                });
    }

    @Test
    public void should_register_rabbit_mq_producer_adapter_when_rabbit_template_present() {
        this.contextRunner
                .withPropertyValues(TransactionalMqProperties.PREFIX + ".enabled=true")
                .withBean(EzDao.class, () -> mock(EzDao.class))
                .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class))
                .run(context -> {
                    Assert.assertTrue(context.containsBean("rabbitMqProducerAdapter"));
                    Assert.assertNotNull(context.getBean(MqProducerRouter.class));
                    Assert.assertTrue(context.containsBean("transactionalMessageRepository"));
                });
    }

    @Test
    public void should_register_kafka_producer_adapter_when_kafka_template_present() {
        this.contextRunner
                .withPropertyValues(TransactionalMqProperties.PREFIX + ".enabled=true")
                .withBean(EzDao.class, () -> mock(EzDao.class))
                .withBean(KafkaTemplate.class, () -> mock(KafkaTemplate.class))
                .run(context -> {
                    Assert.assertTrue(context.containsBean("kafkaProducerAdapter"));
                    Assert.assertNotNull(context.getBean(MqProducerRouter.class));
                });
    }

    @Test
    public void should_register_rabbit_and_kafka_adapters_together() {
        this.contextRunner
                .withPropertyValues(TransactionalMqProperties.PREFIX + ".enabled=true")
                .withBean(EzDao.class, () -> mock(EzDao.class))
                .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class))
                .withBean(KafkaTemplate.class, () -> mock(KafkaTemplate.class))
                .withBean(ConsumerFactory.class, () -> mock(ConsumerFactory.class))
                .run(context -> {
                    Assert.assertTrue(context.containsBean("rabbitMqProducerAdapter"));
                    Assert.assertTrue(context.containsBean("kafkaProducerAdapter"));
                    Assert.assertEquals(2, context.getBeansOfType(org.rdlinux.transactionalmq.core.mq.MqProducerAdapter.class).size());
                });
    }

    @Test
    public void should_fail_when_no_mq_implementation_found() {
        this.contextRunner
                .withPropertyValues(TransactionalMqProperties.PREFIX + ".enabled=true")
                .withBean(EzDao.class, () -> mock(EzDao.class))
                .withClassLoader(new FilteredClassLoader(
                        "org.springframework.amqp.rabbit",
                        "org.rdlinux.transactionalmq.rabbitmq"))
                .run(context -> {
                    Assert.assertNotNull(context.getStartupFailure());
                    Assert.assertTrue(context.getStartupFailure().getMessage().contains("No MqProducerAdapter found"));
                });
    }

    @Test
    public void should_start_with_multiple_transaction_managers_without_primary() {
        this.contextRunner
                .withPropertyValues(TransactionalMqProperties.PREFIX + ".enabled=true")
                .withBean(EzDao.class, () -> mock(EzDao.class))
                .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class))
                .withBean("tmOne", PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
                .withBean("tmTwo", PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
                .run(context -> {
                    Assert.assertNull(context.getStartupFailure());
                    Assert.assertEquals(2, context.getBeansOfType(PlatformTransactionManager.class).size());
                    Assert.assertTrue(context.containsBean("transactionalMessageRepository"));
                    Assert.assertTrue(context.containsBean("txnMqTransactionalService"));
                });
    }

    @Test
    public void should_be_listed_in_spring_factories_as_auto_configuration() {
        String className = TransactionalMqAutoConfiguration.class.getName();
        String rabbitClassName = TransactionalMqRabbitAutoConfiguration.class.getName();
        String kafkaClassName = TransactionalMqKafkaAutoConfiguration.class.getName();
        Assert.assertTrue(SpringFactoriesLoader.loadFactoryNames(EnableAutoConfiguration.class,
                this.getClass().getClassLoader()).contains(className));
        Assert.assertTrue(SpringFactoriesLoader.loadFactoryNames(EnableAutoConfiguration.class,
                this.getClass().getClassLoader()).contains(rabbitClassName));
        Assert.assertTrue(SpringFactoriesLoader.loadFactoryNames(EnableAutoConfiguration.class,
                this.getClass().getClassLoader()).contains(kafkaClassName));
    }

    /**
     * 用于验证默认序列化器往返转换的 Java Bean。
     */
    @Setter
    @Getter
    private static final class SamplePayload {

        /**
         * 样例名称。
         */
        private String name;
        /**
         * 样例数量。
         */
        private int count;

        /**
         * 供 Jackson 构造对象并通过 setter 填充属性。
         */
        private SamplePayload() {
        }

        private SamplePayload(String name, int count) {
            this.name = name;
            this.count = count;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof SamplePayload)) {
                return false;
            }
            SamplePayload other = (SamplePayload) obj;
            return this.count == other.count && (Objects.equals(this.name, other.name));
        }

        @Override
        public int hashCode() {
            int result = this.name != null ? this.name.hashCode() : 0;
            result = 31 * result + this.count;
            return result;
        }
    }

    private static final class CustomMessagePayloadSerializer implements MessagePayloadSerializer {

        @Override
        public String serialize(Object payload) {
            return "custom:" + payload;
        }

        @Override
        public <T> T deserialize(String payloadText, Type targetType) {
            return null;
        }
    }

}
