-- @formatter:off
ALTER TABLE TXN_MESSAGE ADD COLUMN send_order VARCHAR(44) NOT NULL DEFAULT '0';
ALTER TABLE TXN_MESSAGE_HISTORY ADD COLUMN send_order VARCHAR(44) NOT NULL DEFAULT '0';

DROP INDEX idx_txn_message_status_dispatch;
DROP INDEX idx_txn_message_status_update;
DROP INDEX idx_txn_msg_his_status_update;

ALTER TABLE TXN_MESSAGE
    ALTER COLUMN update_time TYPE TIMESTAMP(3),
    ALTER COLUMN next_dispatch_time TYPE TIMESTAMP(3);
ALTER TABLE TXN_MESSAGE_HISTORY
    ALTER COLUMN update_time TYPE TIMESTAMP(3),
    ALTER COLUMN next_dispatch_time TYPE TIMESTAMP(3);

CREATE INDEX idx_txn_message_status_dispatch
    ON TXN_MESSAGE (message_status, next_dispatch_time, send_order, id);
CREATE INDEX idx_txn_message_status_update
    ON TXN_MESSAGE (message_status, update_time, id);
CREATE INDEX idx_txn_msg_his_status_update
    ON TXN_MESSAGE_HISTORY (message_status, update_time, id);
