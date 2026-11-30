CREATE TABLE IF NOT EXISTS processed_events (
    event_id VARCHAR(128) NOT NULL PRIMARY KEY,
    topic VARCHAR(128) NOT NULL,
    processed_at DATETIME(6) NOT NULL
);
