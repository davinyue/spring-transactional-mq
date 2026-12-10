-- Oracle 会隐式提交 DDL，失败后按现有列和索引状态重新执行。
DECLARE
    schema_owner CONSTANT VARCHAR2(128) := SYS_CONTEXT('USERENV', 'CURRENT_SCHEMA');

    FUNCTION has_send_order(p_table_name VARCHAR2) RETURN BOOLEAN IS
        column_count NUMBER;
    BEGIN
        SELECT COUNT(*) INTO column_count
        FROM ALL_TAB_COLUMNS
        WHERE owner = schema_owner AND table_name = p_table_name AND column_name = 'SEND_ORDER';
        RETURN column_count > 0;
    END;

    PROCEDURE drop_existing_index(p_index_name VARCHAR2) IS
        index_count NUMBER;
    BEGIN
        SELECT COUNT(*) INTO index_count
        FROM ALL_INDEXES
        WHERE owner = schema_owner AND index_name = p_index_name;
        IF index_count > 0 THEN
            EXECUTE IMMEDIATE 'DROP INDEX ' || p_index_name;
        END IF;
    END;

    PROCEDURE modify_message_times(p_table_name VARCHAR2) IS
        column_definitions VARCHAR2(100);
    BEGIN
        SELECT LISTAGG(column_name || ' TIMESTAMP(3)', ', ') WITHIN GROUP (ORDER BY column_id)
        INTO column_definitions
        FROM ALL_TAB_COLUMNS
        WHERE owner = schema_owner AND table_name = p_table_name
          AND column_name IN ('UPDATE_TIME', 'NEXT_DISPATCH_TIME')
          AND data_type <> 'TIMESTAMP(3)';
        IF column_definitions IS NOT NULL THEN
            EXECUTE IMMEDIATE 'ALTER TABLE ' || p_table_name || ' MODIFY (' || column_definitions || ')';
        END IF;
    END;
BEGIN
    IF NOT has_send_order('TXN_MESSAGE') THEN
        EXECUTE IMMEDIATE q'[ALTER TABLE TXN_MESSAGE ADD send_order VARCHAR2(44) DEFAULT '0' NOT NULL]';
    END IF;
    IF NOT has_send_order('TXN_MESSAGE_HISTORY') THEN
        EXECUTE IMMEDIATE q'[ALTER TABLE TXN_MESSAGE_HISTORY ADD send_order VARCHAR2(44) DEFAULT '0' NOT NULL]';
    END IF;

    drop_existing_index('IDX_TXN_MESSAGE_STATUS_DISPATCH');
    drop_existing_index('IDX_TXN_MESSAGE_STATUS_UPDATE');
    drop_existing_index('IDX_TXN_MSG_HIS_STATUS_UPDATE');

    modify_message_times('TXN_MESSAGE');
    modify_message_times('TXN_MESSAGE_HISTORY');

    EXECUTE IMMEDIATE 'CREATE INDEX IDX_TXN_MESSAGE_STATUS_DISPATCH
        ON TXN_MESSAGE (message_status, next_dispatch_time, send_order, id)';
    EXECUTE IMMEDIATE 'CREATE INDEX IDX_TXN_MESSAGE_STATUS_UPDATE
        ON TXN_MESSAGE (message_status, update_time, id)';
    EXECUTE IMMEDIATE 'CREATE INDEX IDX_TXN_MSG_HIS_STATUS_UPDATE
        ON TXN_MESSAGE_HISTORY (message_status, update_time, id)';
END;
/
