package org.rdlinux.transactionalmq.core.service;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

import java.sql.SQLException;

/**
 * 识别数据库唯一键冲突。
 */
public final class DuplicateKeyDetector {
    /**
     * 唯一键冲突的 SQLState。
     */
    private static final String UNIQUE_VIOLATION = "23505";

    /**
     * 通用完整性约束冲突的 SQLState。
     */
    private static final String INTEGRITY_CONSTRAINT_VIOLATION = "23000";

    /**
     * Oracle 唯一约束冲突错误码。
     */
    private static final int ORACLE_UNIQUE_ERROR_CODE = 1;

    /**
     * 达梦 DM7/DM8 唯一约束冲突错误码。
     */
    private static final int DM_UNIQUE_ERROR_CODE = -6602;

    /**
     * MySQL 唯一键冲突错误码。
     */
    private static final int MYSQL_UNIQUE_ERROR_CODE = 1062;

    /**
     * SQL Server 主键或唯一约束冲突错误码。
     */
    private static final int SQLSERVER_UNIQUE_CONSTRAINT_ERROR_CODE = 2627;

    /**
     * SQL Server 唯一索引冲突错误码。
     */
    private static final int SQLSERVER_UNIQUE_INDEX_ERROR_CODE = 2601;

    /**
     * 禁止实例化。
     */
    private DuplicateKeyDetector() {
    }

    /**
     * 判断异常是否为唯一键冲突。
     *
     * @param exception 数据完整性异常
     * @return 是否为重复键
     */
    public static boolean isDuplicate(DataIntegrityViolationException exception) {
        if (exception == null) {
            return false;
        }
        if (exception instanceof DuplicateKeyException) {
            return true;
        }
        for (Throwable cause = exception.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException) {
                for (SQLException sql = (SQLException) cause; sql != null; sql = sql.getNextException()) {
                    if (isDuplicateSqlException(sql)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * 根据结构化 SQLState 与厂商错误码判断单个 SQL 异常是否属于唯一键冲突。
     *
     * @param sqlException SQL 异常
     * @return 是否为唯一键冲突
     */
    private static boolean isDuplicateSqlException(SQLException sqlException) {
        String sqlState = sqlException.getSQLState();
        if (UNIQUE_VIOLATION.equals(sqlState)) {
            return true;
        }
        if (!INTEGRITY_CONSTRAINT_VIOLATION.equals(sqlState)) {
            return false;
        }
        int errorCode = sqlException.getErrorCode();
        return errorCode == ORACLE_UNIQUE_ERROR_CODE
                || errorCode == DM_UNIQUE_ERROR_CODE
                || errorCode == MYSQL_UNIQUE_ERROR_CODE
                || errorCode == SQLSERVER_UNIQUE_CONSTRAINT_ERROR_CODE
                || errorCode == SQLSERVER_UNIQUE_INDEX_ERROR_CODE;
    }
}
