"""Local, user-controlled memory core for Protector AI.

This prototype deliberately has no language-model dependency.  It validates
the storage rules first: exact text is preserved, low-risk direct user facts
can auto-activate, sensitive or uncertain claims wait for confirmation,
conflicts stay visible, and deletion removes a memory from search.
"""

from __future__ import annotations

import hashlib
import json
import re
import sqlite3
import uuid
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterable, Mapping, Sequence

from .normalize import normalize_text, normalized_tokens

DIRECT_USER_SOURCES = {"direct_user", "user_correction"}
SENSITIVE_CATEGORIES = {
    "sensitive",
    "relationship",
    "health",
    "finance",
    "security",
    "location",
    "identity",
}
SECRET_KEYS = {
    "password",
    "passwd",
    "secret",
    "secret_key",
    "token",
    "access_token",
    "refresh_token",
    "api_key",
    "private_key",
    "otp",
    "verification_code",
    "رمز",
    "گذرواژه",
    "توکن",
    "کلید_خصوصی",
    "کد_تأیید",
}
_SECRET_ASSIGNMENT_RE = re.compile(
    r"(?i)(?:password|passwd|secret(?:\s*key)?|token|api[\s_-]*key|private[\s_-]*key|"
    r"رمز|گذرواژه|توکن|کلید\s*خصوصی|کد\s*تأیید)"
    r"(?:\s+[^\s:=]{1,30}){0,2}?\s*(?:[:=]|هست|است|می‌باشد|میباشد)\s*[^\s,;؛]{4,}"
)
_EXPORT_TABLES = [
    "sources",
    "entities",
    "entity_aliases",
    "events",
    "memories",
    "memory_sources",
    "memory_entities",
    "relations",
    "memory_revisions",
    "conflicts",
    "conflict_items",
    "memory_proposals",
    "memory_indexes",
    "audit_log",
    "sync_operations",
    "memory_policies",
]


class MemoryCoreError(Exception):
    """Base error for memory-core operations."""


class SecretValueError(MemoryCoreError):
    """Raised before a secret value can enter the memory database."""


class ConfirmationRequiredError(MemoryCoreError):
    """Raised when an operation needs explicit user confirmation."""


class PrivateModeError(MemoryCoreError):
    """Raised when private mode forbids storing a new memory."""


def _now() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def _new_id(prefix: str) -> str:
    return f"{prefix}_{uuid.uuid4().hex}"


def _json_dumps(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, sort_keys=True)


def _json_loads(value: str | None, default: Any) -> Any:
    if not value:
        return default
    try:
        return json.loads(value)
    except json.JSONDecodeError:
        return default


def _contains_secret_key(value: Any) -> bool:
    if isinstance(value, Mapping):
        for key, item in value.items():
            normalized_key = str(key).strip().casefold().replace("-", "_").replace(" ", "_")
            if normalized_key in SECRET_KEYS and item not in (None, "", False):
                return True
            if _contains_secret_key(item):
                return True
    elif isinstance(value, (list, tuple)):
        return any(_contains_secret_key(item) for item in value)
    return False


@dataclass(slots=True)
class MemoryInput:
    text: str
    memory_type: str = "fact"
    scope: str = "global"
    source_kind: str = "direct_user"
    sensitivity: str = "normal"
    confidence: float | None = 1.0
    structured: dict[str, Any] = field(default_factory=dict)
    entity_ids: Sequence[str] = field(default_factory=tuple)
    source_id: str | None = None
    event_id: str | None = None
    quote_text: str | None = None
    valid_from: str | None = None
    valid_until: str | None = None
    event_at: str | None = None
    use_policy: str = "allowed"
    sharing_policy: str = "private"
    fictional: bool = False
    requires_confirmation: bool = False
    supersedes_memory_id: str | None = None


@dataclass(slots=True)
class MemoryResult:
    memory: dict[str, Any]
    proposal: dict[str, Any] | None
    auto_activated: bool
    duplicate: bool = False
    conflict_ids: list[str] = field(default_factory=list)
    confirmation_reasons: list[str] = field(default_factory=list)


class MemoryCore:
    """SQLite-backed memory core.

    ``db_path`` may be a filesystem path or ``:memory:`` for tests.
    """

    def __init__(self, db_path: str | Path = ":memory:", schema_path: str | Path | None = None):
        self.db_path = str(db_path)
        if self.db_path != ":memory:":
            Path(self.db_path).expanduser().parent.mkdir(parents=True, exist_ok=True)
        self.conn = sqlite3.connect(self.db_path)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA foreign_keys = ON")
        self.schema_path = Path(schema_path) if schema_path else Path(__file__).with_name("schema.sql")
        self.initialize()

    def close(self) -> None:
        self.conn.close()

    def __enter__(self) -> "MemoryCore":
        return self

    def __exit__(self, *_exc: object) -> None:
        self.close()

    def initialize(self) -> None:
        schema = self.schema_path.read_text(encoding="utf-8")
        with self.conn:
            self.conn.executescript(schema)

    # ------------------------------------------------------------------
    # Internal helpers
    # ------------------------------------------------------------------
    def _audit(
        self,
        action: str,
        target_type: str,
        target_id: str | None,
        actor: str = "system",
        details: Mapping[str, Any] | None = None,
    ) -> None:
        self.conn.execute(
            """
            INSERT INTO audit_log(id, action, target_type, target_id, actor, details_json, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """,
            (
                _new_id("audit"),
                action,
                target_type,
                target_id,
                actor,
                _json_dumps(dict(details or {})),
                _now(),
            ),
        )

    @staticmethod
    def _row_dict(row: sqlite3.Row | None) -> dict[str, Any] | None:
        return dict(row) if row is not None else None

    def _memory_dict(self, row: sqlite3.Row | Mapping[str, Any]) -> dict[str, Any]:
        memory = dict(row)
        memory["structured"] = _json_loads(memory.pop("structured_json", "{}"), {})
        memory["entity_ids"] = [
            item[0]
            for item in self.conn.execute(
                "SELECT entity_id FROM memory_entities WHERE memory_id = ? ORDER BY entity_id",
                (memory["id"],),
            )
        ]
        memory["open_conflict_ids"] = [
            item[0]
            for item in self.conn.execute(
                """
                SELECT c.id
                FROM conflicts c
                JOIN conflict_items ci ON ci.conflict_id = c.id
                WHERE ci.memory_id = ? AND c.status = 'open'
                ORDER BY c.created_at
                """,
                (memory["id"],),
            )
        ]
        return memory

    def _proposal_dict(self, row: sqlite3.Row | None) -> dict[str, Any] | None:
        return self._row_dict(row)

    def _get_memory_row(self, memory_id: str) -> sqlite3.Row:
        row = self.conn.execute("SELECT * FROM memories WHERE id = ?", (memory_id,)).fetchone()
        if row is None:
            raise MemoryCoreError(f"Memory not found: {memory_id}")
        return row

    def _get_proposal_row(self, proposal_id: str) -> sqlite3.Row:
        row = self.conn.execute(
            "SELECT * FROM memory_proposals WHERE id = ?", (proposal_id,)
        ).fetchone()
        if row is None:
            raise MemoryCoreError(f"Proposal not found: {proposal_id}")
        return row

    def _policy(self, key: str, default: str | None = None) -> str | None:
        row = self.conn.execute(
            "SELECT policy_value FROM memory_policies WHERE policy_key = ?", (key,)
        ).fetchone()
        return row[0] if row else default

    def set_policy(self, key: str, value: str, actor: str = "user") -> None:
        now = _now()
        with self.conn:
            self.conn.execute(
                """
                INSERT INTO memory_policies(id, policy_key, policy_value, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(policy_key) DO UPDATE SET
                    policy_value = excluded.policy_value,
                    updated_at = excluded.updated_at
                """,
                (_new_id("policy"), key, value, now),
            )
            self._audit("policy_set", "memory_policy", key, actor, {"value": value})

    def set_auto_learning(self, enabled: bool, actor: str = "user") -> None:
        self.set_policy("auto_learning", "enabled" if enabled else "disabled", actor=actor)

    def set_private_mode(self, enabled: bool, actor: str = "user") -> None:
        """Turn private mode on or off.

        Private mode is a hard storage boundary: while it is enabled, new
        memories, sources and events are refused instead of being silently
        queued for later.
        """

        self.set_policy("private_mode", "enabled" if enabled else "disabled", actor=actor)

    @property
    def private_mode_enabled(self) -> bool:
        return self._policy("private_mode", "disabled") == "enabled"

    def _assert_storage_allowed(self) -> None:
        if self.private_mode_enabled:
            raise PrivateModeError(
                "Private mode is enabled; nothing was stored. Turn it off explicitly to save memory."
            )

    @staticmethod
    def _assert_no_secret(text: str, structured: Mapping[str, Any]) -> None:
        if _contains_secret_key(structured) or _SECRET_ASSIGNMENT_RE.search(text):
            raise SecretValueError(
                "Secret values are never stored in memory; store only the safe location, without the value."
            )

    # ------------------------------------------------------------------
    # Sources, events, entities and relations
    # ------------------------------------------------------------------
    def add_source(
        self,
        source_type: str,
        *,
        title: str | None = None,
        uri: str | None = None,
        exact_text: str | None = None,
        sensitivity: str = "normal",
        speaker_entity_id: str | None = None,
        event_at: str | None = None,
        metadata: Mapping[str, Any] | None = None,
    ) -> dict[str, Any]:
        self._assert_storage_allowed()
        if exact_text:
            self._assert_no_secret(exact_text, metadata or {})
        source_id = _new_id("source")
        content_hash = (
            hashlib.sha256(exact_text.encode("utf-8")).hexdigest() if exact_text else None
        )
        with self.conn:
            self.conn.execute(
                """
                INSERT INTO sources(
                    id, source_type, title, uri, content_hash, captured_at,
                    event_at, speaker_entity_id, sensitivity, metadata_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    source_id,
                    source_type,
                    title,
                    uri,
                    content_hash,
                    _now(),
                    event_at,
                    speaker_entity_id,
                    sensitivity,
                    _json_dumps(dict(metadata or {})),
                ),
            )
            self._audit("source_added", "source", source_id)
        return self.get_source(source_id)

    def get_source(self, source_id: str) -> dict[str, Any]:
        row = self.conn.execute("SELECT * FROM sources WHERE id = ?", (source_id,)).fetchone()
        if row is None:
            raise MemoryCoreError(f"Source not found: {source_id}")
        result = dict(row)
        result["metadata"] = _json_loads(result.pop("metadata_json"), {})
        return result

    def add_event(
        self,
        event_type: str,
        *,
        exact_text: str | None = None,
        source_id: str | None = None,
        speaker_entity_id: str | None = None,
        occurred_at: str | None = None,
        metadata: Mapping[str, Any] | None = None,
    ) -> dict[str, Any]:
        self._assert_storage_allowed()
        if exact_text:
            self._assert_no_secret(exact_text, metadata or {})
        event_id = _new_id("event")
        with self.conn:
            self.conn.execute(
                """
                INSERT INTO events(
                    id, source_id, event_type, speaker_entity_id, exact_text,
                    normalized_text, occurred_at, recorded_at, metadata_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    event_id,
                    source_id,
                    event_type,
                    speaker_entity_id,
                    exact_text,
                    normalize_text(exact_text or ""),
                    occurred_at,
                    _now(),
                    _json_dumps(dict(metadata or {})),
                ),
            )
            self._audit("event_added", "event", event_id)
        row = self.conn.execute("SELECT * FROM events WHERE id = ?", (event_id,)).fetchone()
        result = dict(row)
        result["metadata"] = _json_loads(result.pop("metadata_json"), {})
        return result

    def add_entity(
        self,
        canonical_name: str,
        entity_type: str = "person",
        *,
        pronunciation: str | None = None,
        description: str | None = None,
        aliases: Iterable[str] = (),
    ) -> dict[str, Any]:
        entity_id = _new_id("entity")
        now = _now()
        with self.conn:
            self.conn.execute(
                """
                INSERT INTO entities(
                    id, entity_type, canonical_name, normalized_name,
                    pronunciation, description, status, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, 'active', ?, ?)
                """,
                (
                    entity_id,
                    entity_type,
                    canonical_name,
                    normalize_text(canonical_name),
                    pronunciation,
                    description,
                    now,
                    now,
                ),
            )
            for alias in aliases:
                self._insert_alias(entity_id, alias)
            self._audit("entity_added", "entity", entity_id)
        return self.get_entity(entity_id)

    def _insert_alias(
        self,
        entity_id: str,
        alias: str,
        alias_type: str = "name",
        context: str | None = None,
        source_id: str | None = None,
    ) -> str:
        alias_id = _new_id("alias")
        self.conn.execute(
            """
            INSERT OR IGNORE INTO entity_aliases(
                id, entity_id, alias, normalized_alias, alias_type,
                context, source_id, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                alias_id,
                entity_id,
                alias,
                normalize_text(alias),
                alias_type,
                context,
                source_id,
                _now(),
            ),
        )
        return alias_id

    def add_alias(
        self,
        entity_id: str,
        alias: str,
        *,
        alias_type: str = "name",
        context: str | None = None,
        source_id: str | None = None,
    ) -> dict[str, Any]:
        self.get_entity(entity_id)
        with self.conn:
            self._insert_alias(entity_id, alias, alias_type, context, source_id)
            self._audit("entity_alias_added", "entity", entity_id, details={"alias": alias})
        return self.get_entity(entity_id)

    def get_entity(self, entity_id: str) -> dict[str, Any]:
        row = self.conn.execute("SELECT * FROM entities WHERE id = ?", (entity_id,)).fetchone()
        if row is None:
            raise MemoryCoreError(f"Entity not found: {entity_id}")
        entity = dict(row)
        entity["aliases"] = [
            dict(item)
            for item in self.conn.execute(
                "SELECT * FROM entity_aliases WHERE entity_id = ? ORDER BY created_at",
                (entity_id,),
            )
        ]
        return entity

    def find_entities(self, name: str) -> list[dict[str, Any]]:
        """Find entities by exact normalized canonical name or alias.

        Similar names are returned as separate entities; this method never
        merges them.
        """

        normalized = normalize_text(name)
        rows = self.conn.execute(
            """
            SELECT DISTINCT e.*
            FROM entities e
            LEFT JOIN entity_aliases a ON a.entity_id = e.id
            WHERE e.status = 'active'
              AND (e.normalized_name = ? OR a.normalized_alias = ?)
            ORDER BY e.canonical_name
            """,
            (normalized, normalized),
        ).fetchall()
        return [self.get_entity(row["id"]) for row in rows]

    def add_relation(
        self,
        from_entity_id: str,
        relation_type: str,
        to_entity_id: str,
        *,
        source_memory_id: str | None = None,
        valid_from: str | None = None,
        valid_until: str | None = None,
    ) -> dict[str, Any]:
        self.get_entity(from_entity_id)
        self.get_entity(to_entity_id)
        relation_id = _new_id("relation")
        now = _now()
        with self.conn:
            self.conn.execute(
                """
                INSERT INTO relations(
                    id, from_entity_id, relation_type, to_entity_id, status,
                    valid_from, valid_until, source_memory_id, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'active', ?, ?, ?, ?, ?)
                """,
                (
                    relation_id,
                    from_entity_id,
                    relation_type,
                    to_entity_id,
                    valid_from,
                    valid_until,
                    source_memory_id,
                    now,
                    now,
                ),
            )
            self._audit("relation_added", "relation", relation_id)
        return dict(
            self.conn.execute("SELECT * FROM relations WHERE id = ?", (relation_id,)).fetchone()
        )

    def merge_entities(
        self,
        source_entity_id: str,
        target_entity_id: str,
        *,
        confirmed: bool = False,
        actor: str = "user",
    ) -> dict[str, Any]:
        if not confirmed:
            raise ConfirmationRequiredError("Entity merge requires explicit user confirmation.")
        if source_entity_id == target_entity_id:
            raise MemoryCoreError("An entity cannot be merged into itself.")
        self.get_entity(source_entity_id)
        self.get_entity(target_entity_id)
        moved_memories = [
            row[0]
            for row in self.conn.execute(
                "SELECT memory_id FROM memory_entities WHERE entity_id = ?", (source_entity_id,)
            )
        ]
        moved_aliases = [
            row[0]
            for row in self.conn.execute(
                "SELECT id FROM entity_aliases WHERE entity_id = ?", (source_entity_id,)
            )
        ]
        moved_relations = [
            dict(row)
            for row in self.conn.execute(
                """
                SELECT id, from_entity_id, to_entity_id FROM relations
                WHERE from_entity_id = ? OR to_entity_id = ?
                """,
                (source_entity_id, source_entity_id),
            )
        ]
        with self.conn:
            for memory_id in moved_memories:
                self.conn.execute(
                    """
                    INSERT OR IGNORE INTO memory_entities(memory_id, entity_id, role)
                    SELECT memory_id, ?, role FROM memory_entities
                    WHERE memory_id = ? AND entity_id = ?
                    """,
                    (target_entity_id, memory_id, source_entity_id),
                )
                self.conn.execute(
                    "DELETE FROM memory_entities WHERE memory_id = ? AND entity_id = ?",
                    (memory_id, source_entity_id),
                )
            self.conn.execute(
                "UPDATE entity_aliases SET entity_id = ? WHERE entity_id = ?",
                (target_entity_id, source_entity_id),
            )
            self.conn.execute(
                "UPDATE relations SET from_entity_id = ?, updated_at = ? WHERE from_entity_id = ?",
                (target_entity_id, _now(), source_entity_id),
            )
            self.conn.execute(
                "UPDATE relations SET to_entity_id = ?, updated_at = ? WHERE to_entity_id = ?",
                (target_entity_id, _now(), source_entity_id),
            )
            self.conn.execute(
                """
                UPDATE entities
                SET status = 'merged', merged_into_entity_id = ?, updated_at = ?
                WHERE id = ?
                """,
                (target_entity_id, _now(), source_entity_id),
            )
            self._audit(
                "entity_merged",
                "entity",
                source_entity_id,
                actor,
                {
                    "target_entity_id": target_entity_id,
                    "moved_memory_ids": moved_memories,
                    "moved_alias_ids": moved_aliases,
                    "moved_relation_ids": [item["id"] for item in moved_relations],
                    "moved_relations": moved_relations,
                },
            )
        return self.get_entity(target_entity_id)

    def split_entity(self, source_entity_id: str, *, actor: str = "user") -> dict[str, Any]:
        entity = self.get_entity(source_entity_id)
        target_entity_id = entity.get("merged_into_entity_id")
        if entity["status"] != "merged" or not target_entity_id:
            raise MemoryCoreError("Entity is not merged.")
        audit = self.conn.execute(
            """
            SELECT * FROM audit_log
            WHERE action = 'entity_merged' AND target_id = ?
            ORDER BY created_at DESC LIMIT 1
            """,
            (source_entity_id,),
        ).fetchone()
        details = _json_loads(audit["details_json"], {}) if audit else {}
        with self.conn:
            for memory_id in details.get("moved_memory_ids", []):
                self.conn.execute(
                    """
                    INSERT OR IGNORE INTO memory_entities(memory_id, entity_id, role)
                    VALUES (?, ?, 'subject')
                    """,
                    (memory_id, source_entity_id),
                )
                self.conn.execute(
                    "DELETE FROM memory_entities WHERE memory_id = ? AND entity_id = ?",
                    (memory_id, target_entity_id),
                )
            for alias_id in details.get("moved_alias_ids", []):
                self.conn.execute(
                    "UPDATE entity_aliases SET entity_id = ? WHERE id = ?",
                    (source_entity_id, alias_id),
                )
            for relation in details.get("moved_relations", []):
                self.conn.execute(
                    """
                    UPDATE relations
                    SET from_entity_id = ?, to_entity_id = ?, updated_at = ?
                    WHERE id = ?
                    """,
                    (
                        relation["from_entity_id"],
                        relation["to_entity_id"],
                        _now(),
                        relation["id"],
                    ),
                )
            self.conn.execute(
                """
                UPDATE entities
                SET status = 'active', merged_into_entity_id = NULL, updated_at = ?
                WHERE id = ?
                """,
                (_now(), source_entity_id),
            )
            self._audit(
                "entity_split",
                "entity",
                source_entity_id,
                actor,
                {"from_entity_id": target_entity_id},
            )
        return self.get_entity(source_entity_id)

    # ------------------------------------------------------------------
    # Memory creation and review
    # ------------------------------------------------------------------
    def _confirmation_reasons(self, item: MemoryInput, conflict_ids: Sequence[str]) -> list[str]:
        reasons: list[str] = []
        if self._policy("auto_learning", "enabled") == "disabled":
            reasons.append("auto_learning_disabled")
        if item.requires_confirmation:
            reasons.append("explicit_confirmation_required")
        if item.sensitivity.casefold() in SENSITIVE_CATEGORIES:
            reasons.append(f"sensitive_{item.sensitivity.casefold()}")
        if item.source_kind not in DIRECT_USER_SOURCES:
            reasons.append(f"source_{item.source_kind}")
        if item.confidence is None:
            reasons.append("confidence_unknown")
        elif item.confidence < 0.8:
            reasons.append("confidence_low")
        if conflict_ids:
            reasons.append("conflict")
        return reasons

    def _find_duplicate(self, item: MemoryInput, normalized: str) -> sqlite3.Row | None:
        return self.conn.execute(
            """
            SELECT * FROM memories
            WHERE normalized_text = ?
              AND scope = ?
              AND memory_type = ?
              AND status IN ('active', 'proposed', 'conflicted')
            ORDER BY recorded_at DESC LIMIT 1
            """,
            (normalized, item.scope, item.memory_type),
        ).fetchone()

    def _conflicting_memory_ids(self, item: MemoryInput) -> list[str]:
        subject_key = item.structured.get("subject_key")
        predicate = item.structured.get("predicate")
        if subject_key is None or predicate is None or "value" not in item.structured:
            return []
        conflicts: list[str] = []
        rows = self.conn.execute(
            """
            SELECT * FROM memories
            WHERE scope = ? AND status IN ('active', 'conflicted')
            """,
            (item.scope,),
        ).fetchall()
        for row in rows:
            if item.supersedes_memory_id and row["id"] == item.supersedes_memory_id:
                continue
            structured = _json_loads(row["structured_json"], {})
            if (
                structured.get("subject_key") == subject_key
                and structured.get("predicate") == predicate
                and structured.get("value") != item.structured.get("value")
            ):
                conflicts.append(row["id"])
        return conflicts

    def propose_memory(self, item: MemoryInput, *, actor: str = "system") -> MemoryResult:
        self._assert_storage_allowed()
        text = item.text.strip()
        if not text:
            raise MemoryCoreError("Memory text must not be empty.")
        if item.confidence is not None and not 0 <= item.confidence <= 1:
            raise MemoryCoreError("Confidence must be between 0 and 1.")
        self._assert_no_secret(text, item.structured)
        if item.sensitivity.casefold() == "secret":
            raise SecretValueError("Secret values are never stored in memory.")
        if item.fictional:
            item.memory_type = "fictional"

        normalized = normalize_text(text)
        duplicate = self._find_duplicate(item, normalized)
        if duplicate is not None:
            proposal = self.conn.execute(
                """
                SELECT * FROM memory_proposals
                WHERE memory_id = ?
                ORDER BY created_at DESC LIMIT 1
                """,
                (duplicate["id"],),
            ).fetchone()
            return MemoryResult(
                memory=self._memory_dict(duplicate),
                proposal=self._proposal_dict(proposal),
                auto_activated=duplicate["status"] == "active",
                duplicate=True,
                conflict_ids=self._memory_dict(duplicate)["open_conflict_ids"],
            )

        conflicting_ids = self._conflicting_memory_ids(item)
        reasons = self._confirmation_reasons(item, conflicting_ids)
        auto_activated = not reasons
        status = "active" if auto_activated else "proposed"
        memory_id = _new_id("memory")
        proposal_id = _new_id("proposal")
        now = _now()

        with self.conn:
            self.conn.execute(
                """
                INSERT INTO memories(
                    id, memory_type, text, normalized_text, structured_json,
                    scope, status, sensitivity, confidence, confidence_reason,
                    valid_from, valid_until, event_at, recorded_at, updated_at,
                    supersedes_memory_id, use_policy, sharing_policy
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    memory_id,
                    item.memory_type,
                    text,
                    normalized,
                    _json_dumps(item.structured),
                    item.scope,
                    status,
                    item.sensitivity,
                    item.confidence,
                    "direct_user" if item.source_kind in DIRECT_USER_SOURCES else item.source_kind,
                    item.valid_from,
                    item.valid_until,
                    item.event_at,
                    now,
                    now,
                    item.supersedes_memory_id,
                    item.use_policy,
                    item.sharing_policy,
                ),
            )
            if item.source_id or item.event_id or item.quote_text:
                self.conn.execute(
                    """
                    INSERT INTO memory_sources(
                        memory_id, source_id, event_id, source_role, quote_text, created_at
                    ) VALUES (?, ?, ?, 'evidence', ?, ?)
                    """,
                    (memory_id, item.source_id, item.event_id, item.quote_text, now),
                )
            for entity_id in item.entity_ids:
                self.conn.execute(
                    """
                    INSERT OR IGNORE INTO memory_entities(memory_id, entity_id, role)
                    VALUES (?, ?, 'subject')
                    """,
                    (memory_id, entity_id),
                )
            self.conn.execute(
                """
                INSERT INTO memory_indexes(
                    memory_id, text_index_status, vector_index_status, indexed_at
                ) VALUES (?, 'indexed', 'not_created', ?)
                """,
                (memory_id, now),
            )
            proposal_status = "auto_activated" if auto_activated else "waiting"
            proposal_reason = (
                "low_risk_direct_user"
                if auto_activated
                else ",".join(reasons)
            )
            self.conn.execute(
                """
                INSERT INTO memory_proposals(
                    id, memory_id, proposal_reason, risk_level, status, created_at
                ) VALUES (?, ?, ?, ?, ?, ?)
                """,
                (
                    proposal_id,
                    memory_id,
                    proposal_reason,
                    "low" if auto_activated else "review",
                    proposal_status,
                    now,
                ),
            )

            conflict_ids: list[str] = []
            if conflicting_ids:
                conflict_id = _new_id("conflict")
                self.conn.execute(
                    """
                    INSERT INTO conflicts(id, conflict_type, status, summary, created_at)
                    VALUES (?, 'value_conflict', 'open', ?, ?)
                    """,
                    (
                        conflict_id,
                        "دو خاطره دربارهٔ یک موضوع و دامنه، مقدارهای ناسازگار دارند.",
                        now,
                    ),
                )
                for conflicting_id in [*conflicting_ids, memory_id]:
                    self.conn.execute(
                        """
                        INSERT OR IGNORE INTO conflict_items(conflict_id, memory_id)
                        VALUES (?, ?)
                        """,
                        (conflict_id, conflicting_id),
                    )
                conflict_ids.append(conflict_id)

            self._audit(
                "memory_auto_activated" if auto_activated else "memory_proposed",
                "memory",
                memory_id,
                actor,
                {"proposal_id": proposal_id, "reasons": reasons, "conflict_ids": conflict_ids},
            )

        return MemoryResult(
            memory=self.get_memory(memory_id),
            proposal=self._proposal_dict(self._get_proposal_row(proposal_id)),
            auto_activated=auto_activated,
            conflict_ids=conflict_ids,
            confirmation_reasons=reasons,
        )

    def add_memory(self, text: str, **kwargs: Any) -> MemoryResult:
        return self.propose_memory(MemoryInput(text=text, **kwargs))

    def get_memory(self, memory_id: str) -> dict[str, Any]:
        return self._memory_dict(self._get_memory_row(memory_id))

    def explain_memory(self, memory_id: str) -> dict[str, Any]:
        """Explain provenance and current use of one memory.

        This is the data behind the accessible "why is this stored?" screen:
        exact text, source evidence, entities, proposals, revisions and
        conflicts stay separate instead of being flattened into a summary.
        """

        memory = self.get_memory(memory_id)
        sources = []
        for row in self.conn.execute(
            """
            SELECT ms.*, s.source_type, s.title, s.uri, s.captured_at,
                   e.event_type, e.exact_text AS event_exact_text,
                   e.occurred_at, e.recorded_at AS event_recorded_at
            FROM memory_sources ms
            LEFT JOIN sources s ON s.id = ms.source_id
            LEFT JOIN events e ON e.id = ms.event_id
            WHERE ms.memory_id = ?
            ORDER BY ms.created_at
            """,
            (memory_id,),
        ):
            sources.append(dict(row))
        entities = [self.get_entity(entity_id) for entity_id in memory["entity_ids"]]
        proposals = [
            dict(row)
            for row in self.conn.execute(
                "SELECT * FROM memory_proposals WHERE memory_id = ? ORDER BY created_at",
                (memory_id,),
            )
        ]
        revisions = []
        for row in self.conn.execute(
            "SELECT * FROM memory_revisions WHERE memory_id = ? ORDER BY created_at",
            (memory_id,),
        ):
            revision = dict(row)
            revision["previous"] = _json_loads(revision.pop("previous_json"), {})
            revision["next"] = _json_loads(revision.pop("next_json"), {})
            revisions.append(revision)
        conflicts = [
            conflict
            for conflict in self.list_conflicts(status=None)
            if memory_id in conflict["memory_ids"]
        ]
        return {
            "memory": memory,
            "sources": sources,
            "entities": entities,
            "proposals": proposals,
            "revisions": revisions,
            "conflicts": conflicts,
            "why_stored": (
                proposals[-1]["proposal_reason"] if proposals else "unknown"
            ),
            "currently_usable": (
                memory["status"] == "active" and memory["use_policy"] == "allowed"
            ),
        }

    def list_memories(
        self,
        *,
        status: str | None = None,
        scope: str | None = None,
        limit: int = 100,
    ) -> list[dict[str, Any]]:
        clauses: list[str] = []
        params: list[Any] = []
        if status:
            clauses.append("status = ?")
            params.append(status)
        if scope:
            clauses.append("scope = ?")
            params.append(scope)
        where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
        rows = self.conn.execute(
            f"SELECT * FROM memories {where} ORDER BY recorded_at DESC LIMIT ?",
            (*params, limit),
        ).fetchall()
        return [self._memory_dict(row) for row in rows]

    def list_review_inbox(self, *, include_auto: bool = True) -> list[dict[str, Any]]:
        statuses = ["waiting", "deferred"]
        if include_auto:
            statuses.append("auto_activated")
        placeholders = ",".join("?" for _ in statuses)
        rows = self.conn.execute(
            f"""
            SELECT p.*, m.text, m.memory_type, m.scope, m.sensitivity, m.status AS memory_status
            FROM memory_proposals p
            JOIN memories m ON m.id = p.memory_id
            WHERE p.status IN ({placeholders})
            ORDER BY p.created_at DESC
            """,
            statuses,
        ).fetchall()
        return [dict(row) for row in rows]

    def approve_proposal(
        self,
        proposal_id: str,
        *,
        edited_text: str | None = None,
        edited_scope: str | None = None,
        edited_sensitivity: str | None = None,
        actor: str = "user",
        reason: str | None = None,
    ) -> dict[str, Any]:
        proposal = self._get_proposal_row(proposal_id)
        if proposal["status"] not in {"waiting", "deferred"}:
            raise MemoryCoreError("Only a waiting or deferred proposal can be approved.")
        memory = self._get_memory_row(proposal["memory_id"])
        new_text = edited_text.strip() if edited_text else memory["text"]
        self._assert_no_secret(new_text, _json_loads(memory["structured_json"], {}))
        now = _now()
        with self.conn:
            self.conn.execute(
                """
                UPDATE memories
                SET text = ?, normalized_text = ?, scope = ?, sensitivity = ?,
                    status = 'active', updated_at = ?
                WHERE id = ?
                """,
                (
                    new_text,
                    normalize_text(new_text),
                    edited_scope or memory["scope"],
                    edited_sensitivity or memory["sensitivity"],
                    now,
                    memory["id"],
                ),
            )
            if memory["supersedes_memory_id"]:
                self.conn.execute(
                    """
                    UPDATE memories
                    SET status = 'superseded', superseded_by_memory_id = ?, updated_at = ?
                    WHERE id = ? AND status IN ('active', 'conflicted', 'proposed')
                    """,
                    (memory["id"], now, memory["supersedes_memory_id"]),
                )
            self.conn.execute(
                """
                UPDATE memory_proposals
                SET status = 'approved', decided_at = ?, decision_reason = ?
                WHERE id = ?
                """,
                (now, reason, proposal_id),
            )
            self.conn.execute(
                """
                INSERT INTO memory_revisions(
                    id, memory_id, revision_type, previous_json, next_json,
                    reason, actor, created_at
                ) VALUES (?, ?, 'approved', ?, ?, ?, ?, ?)
                """,
                (
                    _new_id("revision"),
                    memory["id"],
                    _json_dumps({"status": memory["status"], "text": memory["text"]}),
                    _json_dumps({"status": "active", "text": new_text}),
                    reason,
                    actor,
                    now,
                ),
            )
            self._audit("proposal_approved", "memory", memory["id"], actor, {"proposal_id": proposal_id})
        return self.get_memory(memory["id"])

    def reject_proposal(
        self, proposal_id: str, *, actor: str = "user", reason: str | None = None
    ) -> dict[str, Any]:
        proposal = self._get_proposal_row(proposal_id)
        if proposal["status"] not in {"waiting", "deferred"}:
            raise MemoryCoreError("Only a waiting or deferred proposal can be rejected.")
        now = _now()
        with self.conn:
            self.conn.execute(
                "UPDATE memories SET status = 'rejected', updated_at = ? WHERE id = ?",
                (now, proposal["memory_id"]),
            )
            self.conn.execute(
                """
                UPDATE memory_proposals
                SET status = 'rejected', decided_at = ?, decision_reason = ?
                WHERE id = ?
                """,
                (now, reason, proposal_id),
            )
            self._audit(
                "proposal_rejected",
                "memory",
                proposal["memory_id"],
                actor,
                {"proposal_id": proposal_id, "reason": reason},
            )
        return self.get_memory(proposal["memory_id"])

    def defer_proposal(self, proposal_id: str, *, actor: str = "user") -> dict[str, Any]:
        proposal = self._get_proposal_row(proposal_id)
        if proposal["status"] != "waiting":
            raise MemoryCoreError("Only a waiting proposal can be deferred.")
        with self.conn:
            self.conn.execute(
                "UPDATE memory_proposals SET status = 'deferred' WHERE id = ?",
                (proposal_id,),
            )
            self._audit("proposal_deferred", "memory", proposal["memory_id"], actor)
        return self._proposal_dict(self._get_proposal_row(proposal_id)) or {}

    def mark_auto_reviewed(self, proposal_id: str, *, actor: str = "user") -> dict[str, Any]:
        proposal = self._get_proposal_row(proposal_id)
        if proposal["status"] != "auto_activated":
            raise MemoryCoreError("Only an auto-activated proposal can be marked reviewed.")
        now = _now()
        with self.conn:
            self.conn.execute(
                """
                UPDATE memory_proposals
                SET status = 'reviewed', decided_at = ?
                WHERE id = ?
                """,
                (now, proposal_id),
            )
            self._audit("auto_memory_reviewed", "memory", proposal["memory_id"], actor)
        return self._proposal_dict(self._get_proposal_row(proposal_id)) or {}

    # ------------------------------------------------------------------
    # Search and context retrieval
    # ------------------------------------------------------------------
    def search(
        self,
        query: str,
        *,
        scope: str | None = None,
        include_old: bool = False,
        include_proposed: bool = False,
        limit: int = 20,
        record_use: bool = False,
        reason: str | None = None,
    ) -> list[dict[str, Any]]:
        tokens = normalized_tokens(query)
        if not tokens:
            return []
        statuses = ["active"]
        if include_proposed:
            statuses.append("proposed")
        if include_old:
            statuses.extend(["superseded", "conflicted"])
        status_placeholders = ",".join("?" for _ in statuses)
        params: list[Any] = list(statuses)
        scope_clause = ""
        if scope:
            scope_clause = "AND (m.scope = 'global' OR m.scope = ?)"
            params.append(scope)
        validity_clause = ""
        if not include_old:
            validity_clause = """
                AND (m.valid_from IS NULL OR m.valid_from <= ?)
                AND (m.valid_until IS NULL OR m.valid_until >= ?)
            """
            params.extend([_now(), _now()])

        fts_query = " OR ".join(f'"{token}"' for token in tokens)
        rows = self.conn.execute(
            f"""
            SELECT m.*, bm25(memories_fts) AS rank
            FROM memories_fts
            JOIN memories m ON m.rowid = memories_fts.rowid
            WHERE memories_fts MATCH ?
              AND m.status IN ({status_placeholders})
              AND m.use_policy = 'allowed'
              {scope_clause}
              {validity_clause}
            ORDER BY rank
            LIMIT ?
            """,
            (fts_query, *params, max(limit * 4, limit)),
        ).fetchall()

        normalized_query = normalize_text(query)
        results: list[dict[str, Any]] = []
        for row in rows:
            memory = self._memory_dict(row)
            token_hits = sum(1 for token in tokens if token in memory["normalized_text"].split())
            exact_phrase = normalized_query in memory["normalized_text"]
            memory["search_score"] = token_hits + (2 if exact_phrase else 0)
            memory["why_retrieved"] = (
                "exact_phrase" if exact_phrase else f"matched_{token_hits}_terms"
            )
            results.append(memory)
        results.sort(
            key=lambda item: (item["search_score"], item["recorded_at"]),
            reverse=True,
        )
        results = results[:limit]

        if record_use and results:
            now = _now()
            with self.conn:
                for memory in results:
                    self.conn.execute(
                        "UPDATE memories SET last_used_at = ? WHERE id = ?",
                        (now, memory["id"]),
                    )
                    self._audit(
                        "memory_retrieved",
                        "memory",
                        memory["id"],
                        details={"query": query, "scope": scope, "reason": reason},
                    )
        return results

    def retrieve_context(
        self,
        query: str,
        *,
        scope: str = "global",
        limit: int = 10,
        allow_sensitive: bool = False,
    ) -> list[dict[str, Any]]:
        """Return only active memories allowed for this scope.

        Sensitive memories do not leak into another topic.  A health memory,
        for example, is returned for the health scope or when the caller
        explicitly allows sensitive context.
        """

        candidates = self.search(
            query,
            scope=scope,
            include_old=False,
            include_proposed=False,
            limit=max(limit * 4, limit),
            record_use=False,
        )
        filtered: list[dict[str, Any]] = []
        for memory in candidates:
            sensitivity = str(memory["sensitivity"]).casefold()
            if (
                sensitivity in SENSITIVE_CATEGORIES
                and not allow_sensitive
                and scope.casefold() != sensitivity
                and memory["scope"].casefold() != scope.casefold()
            ):
                continue
            filtered.append(memory)
            if len(filtered) >= limit:
                break
        if filtered:
            now = _now()
            with self.conn:
                for memory in filtered:
                    self.conn.execute(
                        "UPDATE memories SET last_used_at = ? WHERE id = ?",
                        (now, memory["id"]),
                    )
                    self._audit(
                        "memory_context_retrieved",
                        "memory",
                        memory["id"],
                        details={"query": query, "scope": scope},
                    )
        return filtered

    # ------------------------------------------------------------------
    # Revision, conflicts and deletion
    # ------------------------------------------------------------------
    def revise_memory(
        self,
        memory_id: str,
        new_text: str,
        *,
        source_kind: str = "user_correction",
        sensitivity: str | None = None,
        confidence: float | None = 1.0,
        structured: Mapping[str, Any] | None = None,
        actor: str = "user",
        reason: str | None = None,
    ) -> MemoryResult:
        old = self.get_memory(memory_id)
        result = self.propose_memory(
            MemoryInput(
                text=new_text,
                memory_type=old["memory_type"],
                scope=old["scope"],
                source_kind=source_kind,
                sensitivity=sensitivity or old["sensitivity"],
                confidence=confidence,
                structured=dict(structured if structured is not None else old["structured"]),
                entity_ids=old["entity_ids"],
                valid_from=old["valid_from"],
                valid_until=old["valid_until"],
                event_at=old["event_at"],
                use_policy=old["use_policy"],
                sharing_policy=old["sharing_policy"],
                supersedes_memory_id=memory_id,
            ),
            actor=actor,
        )
        if result.auto_activated and not result.duplicate:
            now = _now()
            with self.conn:
                self.conn.execute(
                    """
                    UPDATE memories
                    SET status = 'superseded', superseded_by_memory_id = ?, updated_at = ?
                    WHERE id = ?
                    """,
                    (result.memory["id"], now, memory_id),
                )
                self.conn.execute(
                    """
                    INSERT INTO memory_revisions(
                        id, memory_id, revision_type, previous_json, next_json,
                        reason, actor, created_at
                    ) VALUES (?, ?, 'superseded', ?, ?, ?, ?, ?)
                    """,
                    (
                        _new_id("revision"),
                        memory_id,
                        _json_dumps({"text": old["text"], "status": old["status"]}),
                        _json_dumps({"text": new_text, "status": "active"}),
                        reason,
                        actor,
                        now,
                    ),
                )
                self._audit(
                    "memory_revised",
                    "memory",
                    memory_id,
                    actor,
                    {"replacement_memory_id": result.memory["id"], "reason": reason},
                )
            result.memory = self.get_memory(result.memory["id"])
        return result

    def list_conflicts(self, *, status: str | None = "open") -> list[dict[str, Any]]:
        if status:
            rows = self.conn.execute(
                "SELECT * FROM conflicts WHERE status = ? ORDER BY created_at DESC",
                (status,),
            ).fetchall()
        else:
            rows = self.conn.execute(
                "SELECT * FROM conflicts ORDER BY created_at DESC"
            ).fetchall()
        conflicts: list[dict[str, Any]] = []
        for row in rows:
            conflict = dict(row)
            conflict["memory_ids"] = [
                item[0]
                for item in self.conn.execute(
                    "SELECT memory_id FROM conflict_items WHERE conflict_id = ?",
                    (conflict["id"],),
                )
            ]
            conflict["memories"] = [self.get_memory(mid) for mid in conflict["memory_ids"]]
            conflicts.append(conflict)
        return conflicts

    def resolve_conflict(
        self,
        conflict_id: str,
        chosen_memory_id: str,
        *,
        actor: str = "user",
        reason: str | None = None,
    ) -> dict[str, Any]:
        conflict = self.conn.execute(
            "SELECT * FROM conflicts WHERE id = ?", (conflict_id,)
        ).fetchone()
        if conflict is None:
            raise MemoryCoreError(f"Conflict not found: {conflict_id}")
        if conflict["status"] != "open":
            raise MemoryCoreError("Conflict is not open.")
        memory_ids = [
            row[0]
            for row in self.conn.execute(
                "SELECT memory_id FROM conflict_items WHERE conflict_id = ?", (conflict_id,)
            )
        ]
        if chosen_memory_id not in memory_ids:
            raise MemoryCoreError("Chosen memory is not part of this conflict.")
        now = _now()
        with self.conn:
            for memory_id in memory_ids:
                if memory_id == chosen_memory_id:
                    self.conn.execute(
                        "UPDATE memories SET status = 'active', updated_at = ? WHERE id = ?",
                        (now, memory_id),
                    )
                else:
                    self.conn.execute(
                        """
                        UPDATE memories
                        SET status = 'superseded', superseded_by_memory_id = ?, updated_at = ?
                        WHERE id = ?
                        """,
                        (chosen_memory_id, now, memory_id),
                    )
                self.conn.execute(
                    """
                    UPDATE memory_proposals
                    SET status = CASE WHEN memory_id = ? THEN 'approved' ELSE 'rejected' END,
                        decided_at = ?, decision_reason = ?
                    WHERE memory_id = ? AND status IN ('waiting', 'deferred')
                    """,
                    (chosen_memory_id, now, reason, memory_id),
                )
            self.conn.execute(
                """
                UPDATE conflicts
                SET status = 'resolved', resolution_memory_id = ?, resolved_at = ?
                WHERE id = ?
                """,
                (chosen_memory_id, now, conflict_id),
            )
            self._audit(
                "conflict_resolved",
                "conflict",
                conflict_id,
                actor,
                {"chosen_memory_id": chosen_memory_id, "reason": reason},
            )
        resolved = dict(
            self.conn.execute(
                "SELECT * FROM conflicts WHERE id = ?", (conflict_id,)
            ).fetchone()
        )
        resolved["memory_ids"] = memory_ids
        return resolved

    def soft_delete(self, memory_id: str, *, actor: str = "user") -> dict[str, Any]:
        memory = self.get_memory(memory_id)
        if memory["status"] == "deleted":
            return memory
        now = _now()
        with self.conn:
            self.conn.execute(
                """
                UPDATE memories
                SET status = 'deleted', deleted_at = ?, updated_at = ?
                WHERE id = ?
                """,
                (now, now, memory_id),
            )
            self._audit("memory_soft_deleted", "memory", memory_id, actor)
        return self.get_memory(memory_id)

    def restore(self, memory_id: str, *, actor: str = "user") -> dict[str, Any]:
        memory = self.get_memory(memory_id)
        if memory["status"] != "deleted":
            raise MemoryCoreError("Only a soft-deleted memory can be restored.")
        now = _now()
        with self.conn:
            self.conn.execute(
                """
                UPDATE memories
                SET status = 'active', deleted_at = NULL, updated_at = ?
                WHERE id = ?
                """,
                (now, memory_id),
            )
            self._audit("memory_restored", "memory", memory_id, actor)
        return self.get_memory(memory_id)

    def hard_delete(self, memory_id: str, *, actor: str = "user") -> None:
        """Permanently delete a memory and its search-index entry.

        The raw source is a separate user decision and is not deleted here.
        Audit history keeps only the memory ID, never the deleted text.
        """

        self.get_memory(memory_id)
        now = _now()
        with self.conn:
            self.conn.execute("DELETE FROM memories WHERE id = ?", (memory_id,))
            self.conn.execute(
                """
                INSERT INTO sync_operations(
                    id, device_id, operation_type, target_type, target_id,
                    payload_json, base_version, created_at, applied_at
                ) VALUES (?, 'local', 'hard_delete_tombstone', 'memory', ?, ?, NULL, ?, ?)
                """,
                (
                    _new_id("sync"),
                    memory_id,
                    _json_dumps({"text_stored": False}),
                    now,
                    now,
                ),
            )
            self._audit("memory_hard_deleted", "memory", memory_id, actor)

    # ------------------------------------------------------------------
    # Export, import and integrity
    # ------------------------------------------------------------------
    def export_data(self) -> dict[str, Any]:
        tables: dict[str, list[dict[str, Any]]] = {}
        for table in _EXPORT_TABLES:
            tables[table] = [
                dict(row) for row in self.conn.execute(f"SELECT * FROM {table}")
            ]
        payload = {
            "format": "protector-ai-memory-core",
            "format_version": 2,
            "exported_at": _now(),
            "tables": tables,
            "counts": {table: len(rows) for table, rows in tables.items()},
        }
        payload["checksum_sha256"] = hashlib.sha256(
            _json_dumps(tables).encode("utf-8")
        ).hexdigest()
        return payload

    @staticmethod
    def _validate_export(data: Mapping[str, Any]) -> Mapping[str, Any]:
        if data.get("format") != "protector-ai-memory-core":
            raise MemoryCoreError("Unsupported memory export format.")
        if data.get("format_version") not in {1, 2}:
            raise MemoryCoreError("Unsupported memory export version.")
        tables = data.get("tables")
        if not isinstance(tables, Mapping):
            raise MemoryCoreError("Export data has no tables object.")
        checksum = data.get("checksum_sha256")
        if checksum:
            actual = hashlib.sha256(_json_dumps(tables).encode("utf-8")).hexdigest()
            if actual != checksum:
                raise MemoryCoreError("Memory export checksum does not match; nothing was imported.")
        return tables

    def _table_columns(self, table: str) -> list[str]:
        return [row[1] for row in self.conn.execute(f"PRAGMA table_info({table})")]

    def _row_identity(self, table: str, row: Mapping[str, Any]) -> tuple[Any, ...]:
        if table == "memory_sources":
            return (
                row.get("memory_id"),
                row.get("source_id"),
                row.get("event_id"),
                row.get("source_role"),
            )
        if table == "memory_entities":
            return (row.get("memory_id"), row.get("entity_id"), row.get("role"))
        if table == "conflict_items":
            return (row.get("conflict_id"), row.get("memory_id"))
        if table == "memory_policies":
            return (row.get("policy_key"),)
        return (row.get("id"),)

    @staticmethod
    def _blocked_by_tombstone(
        table: str, row: Mapping[str, Any], tombstones: set[str]
    ) -> bool:
        if not tombstones:
            return False
        if table == "memories":
            return row.get("id") in tombstones
        return any(
            row.get(field) in tombstones
            for field in (
                "memory_id",
                "resolution_memory_id",
                "source_memory_id",
                "supersedes_memory_id",
                "superseded_by_memory_id",
            )
        )

    def preview_import(self, data: Mapping[str, Any]) -> dict[str, Any]:
        """Preview a backup merge without changing the database."""

        tables = self._validate_export(data)
        tombstones = {
            row[0]
            for row in self.conn.execute(
                """
                SELECT target_id FROM sync_operations
                WHERE operation_type = 'hard_delete_tombstone'
                  AND target_type = 'memory'
                """
            )
        }
        summary: dict[str, dict[str, int]] = {}
        differing: list[dict[str, Any]] = []
        blocked_by_tombstone: list[str] = []
        for table in _EXPORT_TABLES:
            columns = self._table_columns(table)
            existing = {
                self._row_identity(table, dict(row)): dict(row)
                for row in self.conn.execute(f"SELECT * FROM {table}")
            }
            counts = {"new": 0, "identical": 0, "differing": 0, "blocked": 0}
            for incoming in tables.get(table, []):
                if self._blocked_by_tombstone(table, incoming, tombstones):
                    counts["blocked"] += 1
                    if table == "memories":
                        blocked_by_tombstone.append(str(incoming.get("id")))
                    continue
                identity = self._row_identity(table, incoming)
                current = existing.get(identity)
                if current is None:
                    counts["new"] += 1
                elif all(current.get(column) == incoming.get(column) for column in columns):
                    counts["identical"] += 1
                else:
                    counts["differing"] += 1
                    differing.append({"table": table, "identity": list(identity)})
            summary[table] = counts
        return {
            "tables": summary,
            "differing": differing,
            "blocked_by_tombstone": blocked_by_tombstone,
            "would_overwrite": False,
        }

    def preview_import_json(self, path: str | Path) -> dict[str, Any]:
        return self.preview_import(json.loads(Path(path).read_text(encoding="utf-8")))

    def merge_import(self, data: Mapping[str, Any], *, actor: str = "user") -> dict[str, Any]:
        """Merge a backup without overwriting existing rows.

        Missing rows are inserted. Identical rows are skipped. A row with
        the same identity but different content is reported and left alone,
        so restoring a backup can never silently replace current memory.
        Hard-deleted memory IDs stay deleted through tombstones.
        """

        self._assert_storage_allowed()
        tables = self._validate_export(data)
        preview = self.preview_import(data)
        inserted: dict[str, int] = {}
        with self.conn:
            self.conn.execute("PRAGMA foreign_keys = OFF")
            try:
                for table in _EXPORT_TABLES:
                    columns = self._table_columns(table)
                    existing = {
                        self._row_identity(table, dict(row)): dict(row)
                        for row in self.conn.execute(f"SELECT * FROM {table}")
                    }
                    placeholders = ",".join("?" for _ in columns)
                    sql = (
                        f"INSERT INTO {table}({','.join(columns)}) "
                        f"VALUES ({placeholders})"
                    )
                    count = 0
                    tombstones = set(preview["blocked_by_tombstone"])
                    for incoming in tables.get(table, []):
                        if self._blocked_by_tombstone(table, incoming, tombstones):
                            continue
                        identity = self._row_identity(table, incoming)
                        if identity in existing:
                            continue
                        self.conn.execute(sql, [incoming.get(column) for column in columns])
                        existing[identity] = dict(incoming)
                        count += 1
                    inserted[table] = count
            finally:
                self.conn.execute("PRAGMA foreign_keys = ON")
            self._audit(
                "memory_backup_merged",
                "memory_database",
                None,
                actor,
                {
                    "inserted": inserted,
                    "differing_count": len(preview["differing"]),
                    "blocked_by_tombstone": preview["blocked_by_tombstone"],
                },
            )
        integrity = self.integrity_check()
        if not integrity["ok"]:
            raise MemoryCoreError(f"Merged database failed integrity check: {integrity}")
        return {"inserted": inserted, "preview": preview, "stats": self.stats()}

    def merge_import_json(self, path: str | Path) -> dict[str, Any]:
        return self.merge_import(json.loads(Path(path).read_text(encoding="utf-8")))

    def export_json(self, path: str | Path) -> Path:
        output = Path(path)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(
            json.dumps(self.export_data(), ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        return output

    def import_data(self, data: Mapping[str, Any]) -> dict[str, int]:
        tables = self._validate_export(data)
        existing = self.conn.execute(
            """
            SELECT
                (SELECT COUNT(*) FROM memories) +
                (SELECT COUNT(*) FROM entities) +
                (SELECT COUNT(*) FROM sources)
            """
        ).fetchone()[0]
        if existing:
            raise MemoryCoreError("Import requires an empty memory database.")
        with self.conn:
            self.conn.execute("PRAGMA foreign_keys = OFF")
            try:
                # Schema initialization inserts the default policy.  The
                # export is authoritative, so remove that seed row first.
                self.conn.execute("DELETE FROM memory_policies")
                for table in _EXPORT_TABLES:
                    rows = tables.get(table, [])
                    if not rows:
                        continue
                    columns = [
                        row[1]
                        for row in self.conn.execute(f"PRAGMA table_info({table})")
                    ]
                    placeholders = ",".join("?" for _ in columns)
                    sql = (
                        f"INSERT INTO {table}({','.join(columns)}) "
                        f"VALUES ({placeholders})"
                    )
                    for row in rows:
                        self.conn.execute(sql, [row.get(column) for column in columns])
            finally:
                self.conn.execute("PRAGMA foreign_keys = ON")
            self._audit("memory_imported", "memory_database", None)
        integrity = self.integrity_check()
        if not integrity["ok"]:
            raise MemoryCoreError(f"Imported database failed integrity check: {integrity}")
        return self.stats()

    def import_json(self, path: str | Path) -> dict[str, int]:
        return self.import_data(json.loads(Path(path).read_text(encoding="utf-8")))

    def export_markdown(self, path: str | Path) -> Path:
        output = Path(path)
        output.parent.mkdir(parents=True, exist_ok=True)
        lines = ["# حافظهٔ Protector AI", ""]
        for status, title in [
            ("active", "خاطره‌های فعال"),
            ("proposed", "پیشنهادهای نیازمند تأیید"),
            ("superseded", "نسخه‌های جایگزین‌شده"),
            ("deleted", "حذف‌شده‌های قابل بازیابی"),
        ]:
            memories = self.list_memories(status=status, limit=10000)
            lines.extend([f"## {title}", ""])
            if not memories:
                lines.extend(["موردی نیست.", ""])
                continue
            for memory in memories:
                lines.append(f"- {memory['text']}")
                lines.append(
                    f"  - نوع: {memory['memory_type']}؛ دامنه: {memory['scope']}؛ "
                    f"حساسیت: {memory['sensitivity']}؛ زمان ثبت: {memory['recorded_at']}"
                )
            lines.append("")
        output.write_text("\n".join(lines), encoding="utf-8")
        return output

    def stats(self) -> dict[str, int]:
        return {
            table: self.conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
            for table in _EXPORT_TABLES
        }

    def integrity_check(self) -> dict[str, Any]:
        integrity = self.conn.execute("PRAGMA integrity_check").fetchone()[0]
        foreign_key_errors = [
            tuple(row) for row in self.conn.execute("PRAGMA foreign_key_check")
        ]
        fts_count = self.conn.execute("SELECT COUNT(*) FROM memories_fts").fetchone()[0]
        memory_count = self.conn.execute("SELECT COUNT(*) FROM memories").fetchone()[0]
        return {
            "ok": integrity == "ok" and not foreign_key_errors and fts_count == memory_count,
            "sqlite_integrity": integrity,
            "foreign_key_errors": foreign_key_errors,
            "memory_count": memory_count,
            "fts_count": fts_count,
            "counts": self.stats(),
        }


__all__ = [
    "ConfirmationRequiredError",
    "MemoryCore",
    "MemoryCoreError",
    "MemoryInput",
    "MemoryResult",
    "PrivateModeError",
    "SecretValueError",
]
