-- D transitional conversation keys include the verified owner; E will migrate this into ai schema.
CREATE TABLE chat_conversation_archive (
    conversation_id VARCHAR(255) PRIMARY KEY,
    archived_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
