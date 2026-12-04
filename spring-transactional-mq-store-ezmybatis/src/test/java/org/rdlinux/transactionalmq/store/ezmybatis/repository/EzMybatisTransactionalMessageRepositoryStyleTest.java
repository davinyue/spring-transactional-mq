package org.rdlinux.transactionalmq.store.ezmybatis.repository;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Date;
import java.util.List;

import org.junit.Assert;
import org.junit.Test;
import org.rdlinux.transactionalmq.core.model.TransactionalMessageRecord;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 事务消息仓储实现风格测试
 */
public class EzMybatisTransactionalMessageRepositoryStyleTest {

    /**
     * 验证仓储实现不再使用手写 SQL
     *
     * @throws Exception 读取源码失败
     */
    @Test
    public void repositoryShouldNotUseRawSqlMethods() throws Exception {
        File sourceFile = new File("src/main/java/org/rdlinux/transactionalmq/store/ezmybatis/repository/"
            + "EzMybatisTransactionalMessageRepository.java");
        String source = new String(Files.readAllBytes(sourceFile.toPath()), StandardCharsets.UTF_8);

        Assert.assertFalse(source.contains("updateBySql"));
        Assert.assertFalse(source.contains("deleteBySql"));
        Assert.assertFalse(source.contains("\"UPDATE "));
        Assert.assertFalse(source.contains("\"DELETE "));
        Assert.assertFalse(source.contains("TABLE.field(\""));
        Assert.assertTrue(source.contains("saveDeadConsumeRetry(TransactionalMessageRecord record)"));
        Assert.assertTrue(source.contains("TransactionalMessageEntityMapper.toHistoryEntity(record)"));
    }

    /**
     * 验证消费重试插入使用独立事务，使唯一键冲突可完整回滚后再被上层处理。
     *
     * @throws Exception 方法反射失败
     */
    @Test
    public void consumeRetrySaveShouldUseRequiresNewTransaction() throws Exception {
        Method method = EzMybatisTransactionalMessageRepository.class.getMethod("saveConsumeRetry",
                TransactionalMessageRecord.class);
        Transactional transactional = method.getAnnotation(Transactional.class);

        Assert.assertNotNull(transactional);
        Assert.assertEquals(Propagation.REQUIRES_NEW, transactional.propagation());
    }

    /**
     * 验证死信历史写入使用独立事务，使唯一键冲突完整回滚后可由上层按已归档处理。
     *
     * @throws Exception 方法反射失败
     */
    @Test
    public void deadConsumeRetrySaveShouldUseRequiresNewTransaction() throws Exception {
        Method method = EzMybatisTransactionalMessageRepository.class.getMethod("saveDeadConsumeRetry",
                TransactionalMessageRecord.class);
        Transactional transactional = method.getAnnotation(Transactional.class);

        Assert.assertNotNull(transactional);
        Assert.assertEquals(Propagation.REQUIRES_NEW, transactional.propagation());
    }

    /**
     * 验证主表回放状态重置必须加入调用方已有事务，保证主表重置与历史回迁原子提交或回滚。
     *
     * @throws Exception 方法反射失败
     */
    @Test
    public void resetMessagesForReplayShouldUseMandatoryTransaction() throws Exception {
        Method method = EzMybatisTransactionalMessageRepository.class.getMethod("resetMessagesForReplay",
                List.class, Date.class);
        Transactional transactional = method.getAnnotation(Transactional.class);

        Assert.assertNotNull(transactional);
        Assert.assertEquals(Propagation.MANDATORY, transactional.propagation());
    }

    /**
     * 验证历史消息批量搬迁和单条搬迁均使用 NESTED 保存点事务，确保撞键或部分抢占时仅回滚当前批。
     *
     * @throws Exception 方法反射失败
     */
    @Test
    public void historyReplayRestoreMethodsShouldUseNestedTransaction() throws Exception {
        Method batchMethod = EzMybatisTransactionalMessageRepository.class.getMethod(
                "restoreHistoryMessagesForReplayBatch", List.class, Date.class);
        Transactional batchTransactional = batchMethod.getAnnotation(Transactional.class);

        Assert.assertNotNull(batchTransactional);
        Assert.assertEquals(Propagation.NESTED, batchTransactional.propagation());

        Method singleMethod = EzMybatisTransactionalMessageRepository.class.getMethod(
                "restoreHistoryMessageForReplay", TransactionalMessageRecord.class, Date.class);
        Transactional singleTransactional = singleMethod.getAnnotation(Transactional.class);

        Assert.assertNotNull(singleTransactional);
        Assert.assertEquals(Propagation.NESTED, singleTransactional.propagation());
    }

}
