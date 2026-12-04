ALTER TABLE TXN_MESSAGE
    ADD COLUMN send_order VARCHAR(44) NOT NULL DEFAULT '0' COMMENT '成功投递顺序值',
    DROP INDEX idx_txn_message_status_dispatch,
    DROP INDEX idx_txn_message_status_update,
    MODIFY COLUMN update_time DATETIME(3) NOT NULL,
    MODIFY COLUMN next_dispatch_time DATETIME(3) NULL,
    ADD INDEX idx_txn_message_status_dispatch (message_status, next_dispatch_time, send_order, id),
    ADD INDEX idx_txn_message_status_update (message_status, update_time, id);

ALTER TABLE TXN_MESSAGE_HISTORY
    ADD COLUMN send_order VARCHAR(44) NOT NULL DEFAULT '0' COMMENT '成功投递顺序值',
    DROP INDEX idx_txn_msg_his_status_update,
    MODIFY COLUMN update_time DATETIME(3) NOT NULL,
    MODIFY COLUMN next_dispatch_time DATETIME(3) NULL,
    ADD INDEX idx_txn_msg_his_status_update (message_status, update_time, id);
