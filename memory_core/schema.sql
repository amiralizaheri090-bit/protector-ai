-- Protector AI memory core, first SQLite schema draft
-- Dates are stored as ISO text in UTC. Display dates are converted in the app.
-- Secret values are never stored in this database.

PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS sources (
    id TEXT PRIMARY KEY,
    source_type TEXT NOT NULL,
    title TEXT,
    uri TEXT,
    content_hash TEXT,
    captured_at TEXT NOT NULL,
    event_at TEXT,
    speaker_entity_id TEXT,
    sensitivity TEXT NOT NULL DEFAULT 'normal',
    metadata_json TEXT NOT NULL DEFAULT '{}'
);

CREATE TABLE IF NOT EXISTS events (
    id TEXT PRIMARY KEY,
    source_id TEXT REFERENCES sources(id) ON DELETE SET NULL,
    event_type TEXT NOT NULL,
    speaker_entity_id TEXT,
    exact_text TEXT,
    normalized_text TEXT,
    occurred_at TEXT,
    recorded_at TEXT NOT NULL,
    metadata_json TEXT NOT NULL DEFAULT '{}'
);

CREATE TABLE IF NOT EXISTS entities (
    id TEXT PRIMARY KEY,
    entity_type TEXT NOT NULL,
    canonical_name TEXT NOT NULL,
    normalized_name TEXT NOT NULL,
    pronunciation TEXT,
    description TEXT,
    status TEXT NOT NULL DEFAULT 'active',
    merged_into_entity_id TEXT REFERENCES entities(id) ON DELETE SET NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS entity_aliases (
    id TEXT PRIMARY KEY,
    entity_id TEXT NOT NULL REFERENCES entities(id) ON DELETE CASCADE,
    alias TEXT NOT NULL,
    normalized_alias TEXT NOT NULL,
    alias_type TEXT NOT NULL DEFAULT 'name',
    context TEXT,
    source_id TEXT REFERENCES sources(id) ON DELETE SET NULL,
    created_at TEXT NOT NULL,
    UNIQUE(entity_id, normalized_alias, alias_type)
);

CREATE TABLE IF NOT EXISTS memories (
    id TEXT PRIMARY KEY,
    memory_type TEXT NOT NULL,
    text TEXT NOT NULL,
    normalized_text TEXT NOT NULL,
    structured_json TEXT NOT NULL DEFAULT '{}',
    scope TEXT NOT NULL DEFAULT 'global',
    status TEXT NOT NULL DEFAULT 'proposed',
    sensitivity TEXT NOT NULL DEFAULT 'normal',
    confidence REAL,
    confidence_reason TEXT,
    valid_from TEXT,
    valid_until TEXT,
    event_at TEXT,
    recorded_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    supersedes_memory_id TEXT REFERENCES memories(id) ON DELETE SET NULL,
    superseded_by_memory_id TEXT REFERENCES memories(id) ON DELETE SET NULL,
    deleted_at TEXT,
    last_used_at TEXT,
    use_policy TEXT NOT NULL DEFAULT 'allowed',
    sharing_policy TEXT NOT NULL DEFAULT 'private'
);

CREATE TABLE IF NOT EXISTS memory_sources (
    memory_id TEXT NOT NULL REFERENCES memories(id) ON DELETE CASCADE,
    source_id TEXT REFERENCES sources(id) ON DELETE SET NULL,
    event_id TEXT REFERENCES events(id) ON DELETE SET NULL,
    source_role TEXT NOT NULL DEFAULT 'evidence',
    quote_text TEXT,
    created_at TEXT NOT NULL,
    PRIMARY KEY(memory_id, source_id, event_id, source_role)
);

CREATE TABLE IF NOT EXISTS memory_entities (
    memory_id TEXT NOT NULL REFERENCES memories(id) ON DELETE CASCADE,
    entity_id TEXT NOT NULL REFERENCES entities(id) ON DELETE CASCADE,
    role TEXT NOT NULL DEFAULT 'subject',
    PRIMARY KEY(memory_id, entity_id, role)
);

CREATE TABLE IF NOT EXISTS relations (
    id TEXT PRIMARY KEY,
    from_entity_id TEXT NOT NULL REFERENCES entities(id) ON DELETE CASCADE,
    relation_type TEXT NOT NULL,
    to_entity_id TEXT NOT NULL REFERENCES entities(id) ON DELETE CASCADE,
    status TEXT NOT NULL DEFAULT 'active',
    valid_from TEXT,
    valid_until TEXT,
    source_memory_id TEXT REFERENCES memories(id) ON DELETE SET NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS memory_revisions (
    id TEXT PRIMARY KEY,
    memory_id TEXT NOT NULL REFERENCES memories(id) ON DELETE CASCADE,
    revision_type TEXT NOT NULL,
    previous_json TEXT,
    next_json TEXT,
    reason TEXT,
    actor TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS conflicts (
    id TEXT PRIMARY KEY,
    conflict_type TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'open',
    summary TEXT NOT NULL,
    resolution_memory_id TEXT REFERENCES memories(id) ON DELETE SET NULL,
    created_at TEXT NOT NULL,
    resolved_at TEXT
);

CREATE TABLE IF NOT EXISTS conflict_items (
    conflict_id TEXT NOT NULL REFERENCES conflicts(id) ON DELETE CASCADE,
    memory_id TEXT NOT NULL REFERENCES memories(id) ON DELETE CASCADE,
    PRIMARY KEY(conflict_id, memory_id)
);

CREATE TABLE IF NOT EXISTS memory_proposals (
    id TEXT PRIMARY KEY,
    memory_id TEXT NOT NULL REFERENCES memories(id) ON DELETE CASCADE,
    proposal_reason TEXT NOT NULL,
    risk_level TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'waiting',
    created_at TEXT NOT NULL,
    decided_at TEXT,
    decision_reason TEXT
);

CREATE TABLE IF NOT EXISTS memory_indexes (
    memory_id TEXT PRIMARY KEY REFERENCES memories(id) ON DELETE CASCADE,
    text_index_status TEXT NOT NULL DEFAULT 'pending',
    vector_index_status TEXT NOT NULL DEFAULT 'not_created',
    embedding_model TEXT,
    vector_id TEXT,
    indexed_at TEXT,
    index_error TEXT
);

CREATE TABLE IF NOT EXISTS audit_log (
    id TEXT PRIMARY KEY,
    action TEXT NOT NULL,
    target_type TEXT NOT NULL,
    target_id TEXT,
    actor TEXT NOT NULL,
    details_json TEXT NOT NULL DEFAULT '{}',
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS sync_operations (
    id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    operation_type TEXT NOT NULL,
    target_type TEXT NOT NULL,
    target_id TEXT NOT NULL,
    payload_json TEXT NOT NULL,
    base_version TEXT,
    created_at TEXT NOT NULL,
    applied_at TEXT
);

CREATE TABLE IF NOT EXISTS memory_policies (
    id TEXT PRIMARY KEY,
    policy_key TEXT NOT NULL UNIQUE,
    policy_value TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_memories_status_scope
    ON memories(status, scope);
CREATE INDEX IF NOT EXISTS idx_memories_recorded_at
    ON memories(recorded_at);
CREATE INDEX IF NOT EXISTS idx_memories_validity
    ON memories(valid_from, valid_until);
CREATE INDEX IF NOT EXISTS idx_entities_normalized_name
    ON entities(normalized_name);
CREATE INDEX IF NOT EXISTS idx_entity_aliases_normalized
    ON entity_aliases(normalized_alias);
CREATE INDEX IF NOT EXISTS idx_memory_entities_entity
    ON memory_entities(entity_id);
CREATE INDEX IF NOT EXISTS idx_proposals_status
    ON memory_proposals(status, created_at);
CREATE INDEX IF NOT EXISTS idx_conflicts_status
    ON conflicts(status, created_at);

-- Full-text index over the normalized memory text.
-- The exact display text remains in memories.text and is never rewritten by search normalization.
CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts5(
    normalized_text,
    content='memories',
    content_rowid='rowid',
    tokenize='unicode61 remove_diacritics 0'
);

CREATE TRIGGER IF NOT EXISTS memories_fts_insert
AFTER INSERT ON memories BEGIN
    INSERT INTO memories_fts(rowid, normalized_text)
    VALUES (new.rowid, new.normalized_text);
END;

CREATE TRIGGER IF NOT EXISTS memories_fts_delete
AFTER DELETE ON memories BEGIN
    INSERT INTO memories_fts(memories_fts, rowid, normalized_text)
    VALUES ('delete', old.rowid, old.normalized_text);
END;

CREATE TRIGGER IF NOT EXISTS memories_fts_update
AFTER UPDATE OF normalized_text ON memories BEGIN
    INSERT INTO memories_fts(memories_fts, rowid, normalized_text)
    VALUES ('delete', old.rowid, old.normalized_text);
    INSERT INTO memories_fts(rowid, normalized_text)
    VALUES (new.rowid, new.normalized_text);
END;

INSERT OR IGNORE INTO memory_policies(id, policy_key, policy_value, updated_at)
VALUES (
    'policy-auto-save',
    'auto_save',
    'low_risk_direct_user_memories_auto_activate_sensitive_or_uncertain_require_confirmation',
    '2026-12-29T00:00:00Z'
);
