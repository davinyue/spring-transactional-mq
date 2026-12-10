-- @formatter:off
CREATE INDEX IF NOT EXISTS idx_txn_msg_his_status_update
    ON TXN_MESSAGE_HISTORY (message_status, update_time, id);
