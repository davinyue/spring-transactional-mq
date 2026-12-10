-- @formatter:off
CREATE INDEX IDX_TXN_MSG_HIS_STATUS_UPDATE
    ON TXN_MESSAGE_HISTORY(message_status, update_time, id);
GO
