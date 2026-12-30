"""Local, user-controlled memory core for Protector AI.

This prototype deliberately has no language-model dependency.  It validates
the storage rules first: exact text is preserved, low-risk direct user facts
can auto-activate, sensitive or uncertain claims wait for confirmation,
conflicts stay visible, and deletion removes a memory from search.
"""

from __future__ import annotations

import hashlib
import hmac
import json
import re
import sqlite3
import unicodedata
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
# Sensitivity is a whitelist.  Anything outside it is never auto-activated:
# an unknown label is stored as plain "sensitive" and sent to the review
# inbox, and a secret-like label is refused outright.
ALLOWED_SENSITIVITIES = SENSITIVE_CATEGORIES | {"normal"}
SECRET_SENSITIVITIES = {
    "secret",
    "credential",
    "credentials",
    "password",
    "passwd",
    "token",
    "api_key",
    "private_key",
}
ALLOWED_USE_POLICIES = {"allowed", "denied"}
ALLOWED_SHARING_POLICIES = {"private", "shared", "public"}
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

# ----------------------------------------------------------------------
# Secret scanning
#
# Two tiers, applied to *every* text-bearing field before storage (memory
# text, quote, structured data, source title/URI/metadata, event text,
# entity name/description, alias, relation type, reasons, actors, and
# every row of an imported backup):
#
# * definite secret -> refused before anything is written;
# * suspicious reference (a credential is mentioned, a safe location is
#   named, a long random-looking token appears) -> a memory goes to the
#   review inbox instead of auto-activating.
# ----------------------------------------------------------------------

_SECRET_KEYWORD = (
    r"(?:pass[\s_-]*word|passwd|pwd|secret(?:\s*key)?|api[\s_-]*key|"
    r"access[\s_-]*token|refresh[\s_-]*token|private[\s_-]*key|token|otp|"
    r"verification[\s_-]*code|credentials?|authorization|"
    r"رمز(?:\s*عبور)?|گذرواژه|توکن|کلید\s*خصوصی|کد\s*تأیید)"
)
_SECRET_VALUE = r"[\"']?([^\s\"',;؛\]\)\}]{4,})"
# keyword [: =] value, also JSON style: "password": "value"
_SECRET_ASSIGN_RE = re.compile(
    rf"[\"']?{_SECRET_KEYWORD}[\"']?"
    rf"(?:\s+(?:من|نمونه|sample|example))?\s*[:=]\s*{_SECRET_VALUE}"
)
# keyword is/equals value (English order) and keyword هست/است value
_SECRET_IS_RE = re.compile(
    rf"(?<!\w){_SECRET_KEYWORD}\s+(?:is|equals|هست|است|می‌باشد|میباشد)\s+{_SECRET_VALUE}"
)
# Persian order: رمز من <value> است
_SECRET_COPULA_RE = re.compile(
    rf"(?<!\w){_SECRET_KEYWORD}(?:\s+من|م)?\s+([^\s,;؛]{{4,}})\s+"
    r"(?:است|هست|می‌باشد|میباشد)(?!\w)"
)
# keyword directly followed by a value-like token: "password hunter2"
_SECRET_ADJACENT_RE = re.compile(
    rf"(?<!\w){_SECRET_KEYWORD}\s+([^\s,;؛:]{{4,}})"
)
_SECRET_MENTION_RE = re.compile(rf"(?<!\w){_SECRET_KEYWORD}(?!\w)")
# Well-known credential shapes, wherever they appear.
_DEFINITE_TOKEN_RES = [
    re.compile(r"-----BEGIN (?:[A-Z ]+ )?PRIVATE KEY-----"),
    re.compile(r"(?i)\bbearer\s+[A-Za-z0-9._~+/=-]{8,}"),
    re.compile(r"(?i)\bbasic\s+[A-Za-z0-9+/=]{16,}"),
    re.compile(r"\bsk-(?:proj-)?[A-Za-z0-9_-]{16,}"),
    re.compile(r"\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}"),
    re.compile(r"\bgithub_pat_[A-Za-z0-9_]{20,}"),
    re.compile(r"\bglpat-[A-Za-z0-9_-]{16,}"),
    re.compile(r"\bAKIA[0-9A-Z]{16}\b"),
    re.compile(r"\bxox[baprs]-[A-Za-z0-9-]{10,}"),
    re.compile(r"\bAIza[0-9A-Za-z_-]{20,}"),
    re.compile(r"\bhf_[A-Za-z0-9]{20,}"),
    re.compile(r"\bnpm_[A-Za-z0-9]{20,}"),
    re.compile(r"\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{4,}"),
    # Telegram bot token and incoming-webhook URLs carry a credential.
    re.compile(r"\b\d{8,}:[A-Za-z0-9_-]{35}\b"),
    re.compile(r"https://hooks\.slack\.com/services/[A-Za-z0-9/]{20,}"),
    re.compile(r"https://discord(?:app)?\.com/api/webhooks/\d+/[A-Za-z0-9_-]{20,}"),
    # URI with an embedded password: scheme://user:password@host
    re.compile(r"[a-z][a-z0-9+.-]*://[^\s/@:]+:[^\s/@]{3,}@", re.IGNORECASE),
    # URI query/fragment credential parameter: ?api_key=... &token=...
    re.compile(
        r"[?&#](?:api[_-]?key|access[_-]?token|refresh[_-]?token|token|"
        r"password|passwd|secret|otp|code)=([^\s&#]{4,})",
        re.IGNORECASE,
    ),
]
_LONG_TOKEN_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9+/=_-]{31,}")
_UUID_RE = re.compile(
    r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", re.IGNORECASE
)
_OWN_ID_RE = re.compile(
    r"^(?:memory|entity|source|event|proposal|conflict|relation|alias|"
    r"audit|sync|policy|revision)_[0-9a-f]{32}$"
)
_PLACEHOLDER_MARKERS = (
    "example",
    "sample",
    "placeholder",
    "redacted",
    "your-",
    "your_",
    "xxx",
    "***",
    "<",
    "os.environ",
    "getenv",
    "process.env",
    "نمونه‌رمز",
)
# Words that follow a credential keyword without being a value.
_COMMON_VALUE_WORDS = {
    "in", "on", "at", "the", "a", "an", "is", "are", "was", "for", "to",
    "of", "manager", "policy", "location", "vault", "required", "needed",
    "stored", "kept", "saved", "located", "available", "unknown", "missing",
    "empty", "none", "null", "true", "false", "enabled", "disabled",
    "usage", "type", "name", "hint", "reference", "ref", "label", "path",
    "provider", "storage", "exists", "reset", "change", "changed",
    "در", "به", "از", "داخل", "خزانه", "امن", "من", "است", "هست", "نیست",
    "لازم", "مشخص", "نامشخص", "ذخیره", "نگه‌داری", "نگهداری", "جای",
    "محل", "مدیریت", "سیاست", "نوع", "نام", "اشاره", "یادآوری",
}
_SECRET_KEY_TOKENS = {
    "password", "passwd", "pwd", "secret", "token", "otp",
    "credential", "credentials", "auth", "authorization", "cookie",
    "session", "bearer", "رمز", "گذرواژه", "توکن",
}
_SECRET_KEY_QUALIFIERS = {
    "location", "hint", "reference", "ref", "type", "name", "label",
    "policy", "required", "enabled", "exists", "stored", "storage",
    "path", "url", "uri", "provider", "manager", "محل", "جای", "نام",
    "نوع", "اشاره",
}

# Tables a signed backup carries.  audit_log and memory_policies are
# deliberately absent: importing them would let a backup inject policy
# (for example turning private mode off) or forge audit history.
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
    "sync_operations",
]
_FORBIDDEN_IMPORT_TABLES = {"audit_log", "memory_policies"}
_STATS_TABLES = [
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
_EXPORT_FORMAT_VERSION = 3
_MIN_SIGNING_KEY_BYTES = 16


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
    """Backward-compatible definite-secret check for structured data."""

    return _secret_scan_level(value) >= 2


def _scan_variant(text: str) -> str:
    """Case-folded, zero-width-free variant used only for secret scanning."""

    value = unicodedata.normalize("NFKC", text)
    value = value.translate(
        str.maketrans(
            {
                "ي": "ی", "ى": "ی", "ك": "ک", "ة": "ه", "ـ": "",
                # Cyrillic/Greek lookalikes must not disguise a keyword.
                "а": "a", "е": "e", "о": "o", "р": "p", "с": "c",
                "х": "x", "у": "y", "і": "i", "ѕ": "s", "һ": "h",
                "ο": "o", "α": "a",
            }
        )
    )
    value = re.sub("[\u200c\u200d\ufeff]", "", value)
    return value.casefold()


def _is_placeholder(value: str) -> bool:
    lowered = value.casefold().strip("\"'.,;؛)]}")
    return any(marker in lowered for marker in _PLACEHOLDER_MARKERS)


def _value_like(token: str) -> bool:
    """True when a token after a credential keyword looks like a value."""

    cleaned = token.strip("\"'.,;؛)]}")
    if len(cleaned) < 4 or cleaned.casefold() in _COMMON_VALUE_WORDS:
        return False
    if _is_placeholder(cleaned):
        return False
    has_digit = any(char.isdigit() for char in cleaned)
    has_letter = any(char.isalpha() for char in cleaned)
    has_symbol = any(not char.isalnum() and char not in "_-" for char in cleaned)
    return (has_digit and has_letter) or has_symbol or (
        cleaned.isascii() and len(cleaned) >= 12
    )


def _text_secret_level(text: str) -> int:
    """0 = clean, 1 = suspicious reference, 2 = definite secret."""

    if not text:
        return 0
    for pattern in _DEFINITE_TOKEN_RES:
        match = pattern.search(text)
        if match:
            # A known credential shape is refused as-is; only a URI
            # parameter value may be an obvious placeholder.
            if match.groups() and _is_placeholder(match.group(1)):
                continue
            return 2
    variant = _scan_variant(text)
    for pattern in (_SECRET_ASSIGN_RE, _SECRET_IS_RE):
        for match in pattern.finditer(variant):
            value = match.group(1).strip("\"'.,;؛)]}")
            if value.casefold() in _COMMON_VALUE_WORDS or _is_placeholder(value):
                continue
            return 2
    for pattern in (_SECRET_COPULA_RE, _SECRET_ADJACENT_RE):
        for match in pattern.finditer(variant):
            if _value_like(match.group(1)):
                return 2
    # Suspicious: a credential is mentioned at all, or a long
    # random-looking token appears without a known credential shape.
    mention_variant = variant.replace("_", " ").replace("-", " ")
    if _SECRET_MENTION_RE.search(mention_variant):
        return 1
    for match in _LONG_TOKEN_RE.finditer(text):
        token = match.group(0)
        if _UUID_RE.match(token) or _OWN_ID_RE.match(token):
            continue
        if any(char.isdigit() for char in token) and any(
            char.isalpha() for char in token
        ):
            return 1
    return 0


def _key_tokens(key: Any) -> list[str]:
    spaced = re.sub(r"(?<=[a-z0-9])(?=[A-Z])", " ", str(key))
    spaced = re.sub(r"(?<=[A-Z])(?=[A-Z][a-z])", " ", spaced)
    return [
        token
        for token in re.split(
            r"[^0-9a-z\u0600-\u06ff]+", _scan_variant(spaced), flags=re.UNICODE
        )
        if token
    ]


def _is_secret_key(key: Any) -> tuple[bool, bool]:
    """Return (is_secret_key, has_safe_qualifier) for a structured key."""

    tokens = _key_tokens(key)
    joined = "_".join(tokens)
    is_secret = (
        bool(set(tokens) & _SECRET_KEY_TOKENS)
        or joined in SECRET_KEYS
        or ("api" in tokens and "key" in tokens)
        or ("private" in tokens and "key" in tokens)
        or ("verification" in tokens and "code" in tokens)
        or ("کلید" in tokens and "خصوصی" in tokens)
        or ("کد" in tokens and "تأیید" in tokens)
        or ("رمز" in tokens and "عبور" in tokens)
    )
    qualified = bool(set(tokens) & _SECRET_KEY_QUALIFIERS)
    return is_secret, qualified


def _secret_scan_level(value: Any) -> int:
    """Scan any field value recursively; see _text_secret_level tiers."""

    if value is None or isinstance(value, bool):
        return 0
    if isinstance(value, str):
        return _text_secret_level(value)
    if isinstance(value, (int, float)):
        return 0
    if isinstance(value, Mapping):
        level = 0
        for key, item in value.items():
            level = max(level, _text_secret_level(str(key)))
            is_secret, qualified = _is_secret_key(key)
            if is_secret and item not in (None, "", False):
                if qualified or item is True:
                    level = max(level, 1)
                elif isinstance(item, str) and _is_placeholder(item):
                    level = max(level, 1)
                else:
                    # A value (or container) under a credential key.
                    return 2
            level = max(level, _secret_scan_level(item))
            if level >= 2:
                return 2
        return level
    if isinstance(value, (list, tuple, set)):
        level = 0
        for item in value:
            level = max(level, _secret_scan_level(item))
            if level >= 2:
                return 2
        return level
    return _text_secret_level(str(value))


def _canonical_sensitivity(value: Any) -> str | None:
    if not isinstance(value, str):
        return None
    normalized = re.sub(r"[\s-]+", "_", value.strip().casefold())
    return normalized if normalized in ALLOWED_SENSITIVITIES else None


def _is_secret_sensitivity(value: Any) -> bool:
    if not isinstance(value, str):
        return False
    normalized = re.sub(r"[\s-]+", "_", value.strip().casefold())
    return normalized in SECRET_SENSITIVITIES or "secret" in normalized.split("_")


def _signing_key_bytes(signing_key: str | bytes | None) -> bytes:
    """Return explicit key bytes; the key itself is never stored anywhere."""

    if signing_key is None:
        raise MemoryCoreError(
            "An explicit export signing key is required; it is not stored."
        )
    key = signing_key.encode("utf-8") if isinstance(signing_key, str) else bytes(signing_key)
    if len(key) < _MIN_SIGNING_KEY_BYTES:
        raise MemoryCoreError(
            f"Export signing key must be at least {_MIN_SIGNING_KEY_BYTES} bytes."
        )
    return key


def _canonical_bytes(value: Any) -> bytes:
    try:
        return json.dumps(
            value, ensure_ascii=False, sort_keys=True, separators=(",", ":")
        ).encode("utf-8")
    except (TypeError, ValueError) as exc:
        raise MemoryCoreError("Memory export is not valid JSON data.") from exc


def _attach_signature(
    payload: dict[str, Any], signing_key: str | bytes
) -> dict[str, Any]:
    """Attach the mandatory checksum and HMAC signature to a backup."""

    key = _signing_key_bytes(signing_key)
    payload["checksum_sha256"] = hashlib.sha256(
        _canonical_bytes(payload["tables"])
    ).hexdigest()
    signed = {
        field: payload[field]
        for field in (
            "format", "format_version", "exported_at", "tables", "counts",
            "checksum_sha256",
        )
    }
    payload["signature_algorithm"] = "HMAC-SHA256"
    payload["signature_hmac_sha256"] = hmac.new(
        key, _canonical_bytes(signed), hashlib.sha256
    ).hexdigest()
    return payload


def _verify_signature(data: Mapping[str, Any], signing_key: str | bytes) -> None:
    key = _signing_key_bytes(signing_key)
    checksum = data.get("checksum_sha256")
    if not isinstance(checksum, str) or not checksum:
        raise MemoryCoreError(
            "Memory export checksum is missing; nothing was imported."
        )
    actual_checksum = hashlib.sha256(_canonical_bytes(data["tables"])).hexdigest()
    if not hmac.compare_digest(actual_checksum, checksum):
        raise MemoryCoreError(
            "Memory export checksum does not match; nothing was imported."
        )
    if data.get("signature_algorithm") != "HMAC-SHA256":
        raise MemoryCoreError(
            "Memory export signature is missing; nothing was imported."
        )
    signature = data.get("signature_hmac_sha256")
    if not isinstance(signature, str) or not signature:
        raise MemoryCoreError(
            "Memory export signature is missing; nothing was imported."
        )
    signed = {
        field: data[field]
        for field in (
            "format", "format_version", "exported_at", "tables", "counts",
            "checksum_sha256",
        )
    }
    expected = hmac.new(key, _canonical_bytes(signed), hashlib.sha256).hexdigest()
    if not hmac.compare_digest(expected, signature):
        raise MemoryCoreError(
            "Memory export signature does not match; nothing was imported."
        )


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
        # The audit log is storage too: a secret must not enter through an
        # actor name, a reason, an alias or any other detail field.
        self._assert_no_secret_values(action, target_type, target_id, actor, details or {})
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
        # Private mode closes every write path.  The single exception is
        # turning private mode itself off; re-enabling it while it is
        # already on is a no-op and writes nothing.
        if self.private_mode_enabled:
            if key == "private_mode" and value == "enabled":
                return
            if not (key == "private_mode" and value == "disabled"):
                self._assert_storage_allowed()
        self._assert_no_secret_values(key, value, actor)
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

        Private mode is a hard storage boundary: while it is enabled,
        every write path is refused instead of being silently queued for
        later -- memories, sources, events, entities, aliases, relations,
        entity merge/split, proposal decisions, conflict resolution,
        delete/restore, import/merge, policy changes and file export.
        Reads still work, but search/retrieval record nothing.  Turning
        private mode off is the one write that stays allowed.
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
    def _assert_no_secret_values(*values: Any) -> bool:
        """Refuse definite secrets in any field; return True if suspicious."""

        level = 0
        for value in values:
            level = max(level, _secret_scan_level(value))
        if level >= 2:
            raise SecretValueError(
                "Secret values are never stored in memory; store only the safe location, without the value."
            )
        return level == 1

    @staticmethod
    def _assert_no_secret(text: str, structured: Mapping[str, Any]) -> bool:
        return MemoryCore._assert_no_secret_values(text, structured)

    def _tombstoned_memory_ids(self) -> set[str]:
        return {
            row[0]
            for row in self.conn.execute(
                """
                SELECT target_id FROM sync_operations
                WHERE operation_type = 'hard_delete_tombstone'
                  AND target_type = 'memory'
                """
            )
        }

    def _require_memory(self, memory_id: str) -> sqlite3.Row:
        if memory_id in self._tombstoned_memory_ids():
            raise MemoryCoreError(f"Memory was hard-deleted and stays deleted: {memory_id}")
        return self._get_memory_row(memory_id)

    def _require_entity(self, entity_id: str) -> dict[str, Any]:
        return self.get_entity(entity_id)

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
        if _is_secret_sensitivity(sensitivity):
            raise SecretValueError("Secret values are never stored in memory.")
        suspicious = self._assert_no_secret_values(
            source_type, title, uri, exact_text, metadata or {}
        )
        # Whitelist sensitivity; an unknown label or a suspicious
        # credential reference is stored as sensitive, never as normal.
        sensitivity = _canonical_sensitivity(sensitivity) or "sensitive"
        if suspicious and sensitivity == "normal":
            sensitivity = "security"
        if speaker_entity_id is not None:
            self._require_entity(speaker_entity_id)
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
        self._assert_no_secret_values(event_type, exact_text, metadata or {})
        if source_id is not None:
            self.get_source(source_id)
        if speaker_entity_id is not None:
            self._require_entity(speaker_entity_id)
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
        self._assert_storage_allowed()
        alias_list = list(aliases)
        self._assert_no_secret_values(
            canonical_name, entity_type, pronunciation, description, alias_list
        )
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
            for alias in alias_list:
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
        self._assert_storage_allowed()
        self._assert_no_secret_values(alias, alias_type, context)
        self.get_entity(entity_id)
        if source_id is not None:
            self.get_source(source_id)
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
        self._assert_storage_allowed()
        self._assert_no_secret_values(relation_type)
        self.get_entity(from_entity_id)
        self.get_entity(to_entity_id)
        if source_memory_id is not None:
            self._require_memory(source_memory_id)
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
        self._assert_storage_allowed()
        self._assert_no_secret_values(actor)
        if not confirmed:
            raise ConfirmationRequiredError("Entity merge requires explicit user confirmation.")
        if source_entity_id == target_entity_id:
            raise MemoryCoreError("An entity cannot be merged into itself.")
        source_entity = self.get_entity(source_entity_id)
        target_entity = self.get_entity(target_entity_id)
        if source_entity["status"] != "active" or target_entity["status"] != "active":
            raise MemoryCoreError("Only active entities can be merged.")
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
        self._assert_storage_allowed()
        self._assert_no_secret_values(actor)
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
        tombstones = self._tombstoned_memory_ids()
        with self.conn:
            for memory_id in details.get("moved_memory_ids", []):
                # A memory hard-deleted after the merge stays deleted;
                # its tombstone blocks recreating the link.
                if memory_id in tombstones or self.conn.execute(
                    "SELECT 1 FROM memories WHERE id = ?", (memory_id,)
                ).fetchone() is None:
                    continue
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
    def _confirmation_reasons(
        self,
        item: MemoryInput,
        conflict_ids: Sequence[str],
        extra_reasons: Sequence[str] = (),
    ) -> list[str]:
        reasons: list[str] = list(extra_reasons)
        if self._policy("auto_learning", "enabled") == "disabled":
            reasons.append("auto_learning_disabled")
        if item.requires_confirmation:
            reasons.append("explicit_confirmation_required")
        sensitivity = _canonical_sensitivity(item.sensitivity)
        if sensitivity in SENSITIVE_CATEGORIES:
            reasons.append(f"sensitive_{sensitivity}")
        if item.source_kind.strip() not in DIRECT_USER_SOURCES:
            reasons.append(f"source_{item.source_kind.strip()}")
        if item.confidence is None:
            reasons.append("confidence_unknown")
        elif item.confidence < 0.8:
            reasons.append("confidence_low")
        if item.sharing_policy.strip().casefold() != "private":
            reasons.append("sharing_not_private")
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
        if item.confidence is not None and (
            isinstance(item.confidence, bool) or not 0 <= item.confidence <= 1
        ):
            raise MemoryCoreError("Confidence must be between 0 and 1.")
        if _is_secret_sensitivity(item.sensitivity):
            raise SecretValueError("Secret values are never stored in memory.")
        # Every text-bearing field is scanned, not just the memory text:
        # quote, structured data, type, scope, source kind and policies
        # must not become a side channel for a credential.
        suspicious = self._assert_no_secret_values(
            text,
            item.structured,
            item.quote_text,
            item.memory_type,
            item.scope,
            item.source_kind,
            item.use_policy,
            item.sharing_policy,
            actor,
        )
        extra_reasons: list[str] = []
        if suspicious:
            extra_reasons.append("possible_secret_reference")
        # Sensitivity whitelist: unknown labels are stored as sensitive
        # and reviewed, never auto-activated under an invented label.
        canonical_sensitivity = _canonical_sensitivity(item.sensitivity)
        if canonical_sensitivity is None:
            extra_reasons.append("unknown_sensitivity")
            item.sensitivity = "sensitive"
        else:
            item.sensitivity = canonical_sensitivity
        use_policy = item.use_policy.strip().casefold()
        if use_policy not in ALLOWED_USE_POLICIES:
            extra_reasons.append("unknown_use_policy")
            item.use_policy = "denied"
        else:
            item.use_policy = use_policy
        sharing_policy = item.sharing_policy.strip().casefold()
        if sharing_policy not in ALLOWED_SHARING_POLICIES:
            extra_reasons.append("unknown_sharing_policy")
            item.sharing_policy = "private"
        else:
            item.sharing_policy = sharing_policy
        item.source_kind = item.source_kind.strip()
        item.scope = item.scope.strip() or "global"
        item.memory_type = item.memory_type.strip() or "fact"
        # References must exist and must not point at a hard-deleted
        # memory; a tombstone is final in every path.
        if item.source_id is not None:
            self.get_source(item.source_id)
        if item.event_id is not None and self.conn.execute(
            "SELECT 1 FROM events WHERE id = ?", (item.event_id,)
        ).fetchone() is None:
            raise MemoryCoreError(f"Event not found: {item.event_id}")
        for entity_id in item.entity_ids:
            self._require_entity(entity_id)
        if item.supersedes_memory_id is not None:
            self._require_memory(item.supersedes_memory_id)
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
        reasons = self._confirmation_reasons(item, conflicting_ids, extra_reasons)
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
            SELECT p.*, m.text, m.memory_type, m.scope, m.sensitivity,
                   m.use_policy, m.sharing_policy, m.status AS memory_status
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
        self._assert_storage_allowed()
        proposal = self._get_proposal_row(proposal_id)
        if proposal["status"] not in {"waiting", "deferred"}:
            raise MemoryCoreError("Only a waiting or deferred proposal can be approved.")
        memory = self._require_memory(proposal["memory_id"])
        if memory["status"] != "proposed":
            raise MemoryCoreError("Only a proposed memory can be approved into active use.")
        new_text = edited_text.strip() if edited_text else memory["text"]
        if not new_text:
            raise MemoryCoreError("Memory text must not be empty.")
        # Re-scan everything that would become active, including the
        # stored quote and structured data, not just the edited text.
        quotes = [
            row[0]
            for row in self.conn.execute(
                "SELECT quote_text FROM memory_sources WHERE memory_id = ?",
                (memory["id"],),
            )
        ]
        self._assert_no_secret_values(
            new_text,
            _json_loads(memory["structured_json"], {}),
            quotes,
            edited_scope,
            reason,
            actor,
        )
        final_sensitivity_raw = edited_sensitivity or memory["sensitivity"]
        if _is_secret_sensitivity(final_sensitivity_raw):
            raise SecretValueError("Secret values are never stored in memory.")
        final_sensitivity = _canonical_sensitivity(final_sensitivity_raw)
        if final_sensitivity is None:
            raise MemoryCoreError(
                "Sensitivity must be one of the allowed values: "
                + ", ".join(sorted(ALLOWED_SENSITIVITIES))
            )
        if memory["use_policy"] not in ALLOWED_USE_POLICIES:
            raise MemoryCoreError("Memory use policy is not an allowed value.")
        if memory["sharing_policy"] not in ALLOWED_SHARING_POLICIES:
            raise MemoryCoreError("Memory sharing policy is not an allowed value.")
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
                    (edited_scope.strip() if edited_scope else memory["scope"]),
                    final_sensitivity,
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
        self._assert_storage_allowed()
        self._assert_no_secret_values(reason, actor)
        proposal = self._get_proposal_row(proposal_id)
        if proposal["status"] not in {"waiting", "deferred"}:
            raise MemoryCoreError("Only a waiting or deferred proposal can be rejected.")
        memory = self._require_memory(proposal["memory_id"])
        if memory["status"] != "proposed":
            raise MemoryCoreError("Only a proposed memory can be rejected.")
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
        self._assert_storage_allowed()
        self._assert_no_secret_values(actor)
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
        self._assert_storage_allowed()
        self._assert_no_secret_values(actor)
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

        # Recording use is a write: private mode records nothing, and the
        # raw query text is never stored in the audit log.
        if record_use and results and not self.private_mode_enabled:
            self._assert_no_secret_values(reason)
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
                        details={"scope": scope, "reason": reason},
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
            # An unknown sensitivity label is treated as sensitive.
            sensitivity = _canonical_sensitivity(memory["sensitivity"]) or "sensitive"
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
        if filtered and not self.private_mode_enabled:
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
                        details={"scope": scope},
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
        self._assert_storage_allowed()
        self._assert_no_secret_values(reason, actor)
        self._require_memory(memory_id)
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
        self._assert_storage_allowed()
        self._assert_no_secret_values(reason, actor)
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
        chosen = self._require_memory(chosen_memory_id)
        if chosen["status"] not in {"proposed", "active", "conflicted"}:
            raise MemoryCoreError("Chosen memory cannot become active from its current status.")
        self._assert_no_secret_values(
            chosen["text"], _json_loads(chosen["structured_json"], {})
        )
        if _canonical_sensitivity(chosen["sensitivity"]) is None:
            raise MemoryCoreError("Chosen memory sensitivity is not an allowed value.")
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
                        WHERE id = ? AND status IN ('proposed', 'active', 'conflicted')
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
        self._assert_storage_allowed()
        self._assert_no_secret_values(actor)
        self._require_memory(memory_id)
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
        self._assert_storage_allowed()
        self._assert_no_secret_values(actor)
        # A hard-delete tombstone is final: restore can never resurrect it.
        self._require_memory(memory_id)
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

        self._assert_storage_allowed()
        self._assert_no_secret_values(actor)
        self.get_memory(memory_id)
        now = _now()
        with self.conn:
            self.conn.execute("DELETE FROM memories WHERE id = ?", (memory_id,))
            if memory_id not in self._tombstoned_memory_ids():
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
    #
    # A backup is signed, not just checksummed: export requires an
    # explicit signing key, the checksum is mandatory, and an
    # HMAC-SHA256 signature over the whole payload is verified before
    # preview, merge or import touches the database.  The key is used
    # in memory only and is never stored in the database or the backup.
    # Unsigned or older-format backups are refused; re-export from the
    # original database with a key instead.
    #
    # Imported policy and audit rows are refused, imported active
    # memories arrive as proposals for review, and hard-delete
    # tombstones from this database (or from the backup itself) block
    # resurrection in preview, merge and import alike.
    # ------------------------------------------------------------------
    def export_data(self, *, signing_key: str | bytes) -> dict[str, Any]:
        # Producing a backup is a storage path too: private mode blocks
        # it along with file export, import and merge.
        self._assert_storage_allowed()
        tables: dict[str, list[dict[str, Any]]] = {}
        for table in _EXPORT_TABLES:
            tables[table] = [
                dict(row) for row in self.conn.execute(f"SELECT * FROM {table}")
            ]
        # A definite secret must not leave through a backup either, even
        # if it entered a legacy database before scanning existed.
        for rows in tables.values():
            for row in rows:
                for value in row.values():
                    if isinstance(value, str) and _secret_scan_level(value) >= 2:
                        raise SecretValueError(
                            "Export refused: a stored field contains a secret value. "
                            "Delete that record before exporting."
                        )
        payload: dict[str, Any] = {
            "format": "protector-ai-memory-core",
            "format_version": _EXPORT_FORMAT_VERSION,
            "exported_at": _now(),
            "tables": tables,
            "counts": {table: len(rows) for table, rows in tables.items()},
        }
        return _attach_signature(payload, signing_key)

    def _validate_export(
        self, data: Mapping[str, Any], signing_key: str | bytes
    ) -> dict[str, list[dict[str, Any]]]:
        if not isinstance(data, Mapping):
            raise MemoryCoreError("Memory export must be a JSON object.")
        if data.get("format") != "protector-ai-memory-core":
            raise MemoryCoreError("Unsupported memory export format.")
        if data.get("format_version") != _EXPORT_FORMAT_VERSION:
            raise MemoryCoreError(
                "Unsupported or unsigned memory export version; "
                "re-export from the original database with a signing key."
            )
        known_keys = {
            "format", "format_version", "exported_at", "tables", "counts",
            "checksum_sha256", "signature_algorithm", "signature_hmac_sha256",
        }
        if set(data) - known_keys:
            raise MemoryCoreError("Memory export has unknown top-level fields.")
        if not isinstance(data.get("exported_at"), str) or not data["exported_at"]:
            raise MemoryCoreError("Memory export has no export timestamp.")
        tables = data.get("tables")
        if not isinstance(tables, Mapping):
            raise MemoryCoreError("Export data has no tables object.")
        for table in _FORBIDDEN_IMPORT_TABLES:
            if tables.get(table):
                raise MemoryCoreError(
                    f"Imported {table} rows are refused; policy and audit "
                    "history are never imported."
                )
        unknown_tables = set(tables) - set(_EXPORT_TABLES) - _FORBIDDEN_IMPORT_TABLES
        if unknown_tables:
            raise MemoryCoreError(
                f"Memory export has unknown tables: {sorted(unknown_tables)}"
            )
        missing_tables = set(_EXPORT_TABLES) - set(tables)
        if missing_tables:
            raise MemoryCoreError(
                f"Memory export is missing tables: {sorted(missing_tables)}"
            )
        counts = data.get("counts")
        if not isinstance(counts, Mapping) or set(counts) != set(_EXPORT_TABLES):
            raise MemoryCoreError("Memory export counts do not match its tables.")
        clean_tables: dict[str, list[dict[str, Any]]] = {}
        for table in _EXPORT_TABLES:
            rows = tables[table]
            if not isinstance(rows, list) or counts[table] != len(rows):
                raise MemoryCoreError("Memory export counts do not match its tables.")
            clean_tables[table] = rows
        # Mandatory checksum and mandatory HMAC signature, verified with
        # the explicit key before any row is trusted.
        _verify_signature(data, signing_key)
        for table in _EXPORT_TABLES:
            clean_tables[table] = [
                self._validate_import_row(table, row) for row in clean_tables[table]
            ]
            identities = [
                self._row_identity(table, row) for row in clean_tables[table]
            ]
            if len(set(identities)) != len(identities):
                raise MemoryCoreError(f"Memory export has duplicate {table} rows.")
        alias_keys = [
            (row["entity_id"], row["normalized_alias"], row["alias_type"])
            for row in clean_tables["entity_aliases"]
        ]
        if len(set(alias_keys)) != len(alias_keys):
            raise MemoryCoreError("Memory export has duplicate entity aliases.")
        return clean_tables

    def _validate_import_row(self, table: str, row: Any) -> dict[str, Any]:
        if not isinstance(row, Mapping):
            raise MemoryCoreError(f"Imported {table} row is not an object.")
        columns = self._table_columns(table)
        if set(row) != set(columns):
            raise MemoryCoreError(
                f"Imported {table} row has missing or unknown columns."
            )
        info = {
            item[1]: item for item in self.conn.execute(f"PRAGMA table_info({table})")
        }
        clean = dict(row)
        for column in columns:
            value = clean[column]
            if isinstance(value, bool) or not isinstance(
                value, (str, int, float, type(None))
            ):
                raise MemoryCoreError(f"Imported {table}.{column} has a bad type.")
            if column == "confidence":
                if value is not None and (
                    not isinstance(value, (int, float)) or not 0 <= value <= 1
                ):
                    raise MemoryCoreError("Imported memory confidence is out of range.")
            elif value is not None and not isinstance(value, str):
                raise MemoryCoreError(f"Imported {table}.{column} has a bad type.")
            if info[column][3] and value is None:
                raise MemoryCoreError(f"Imported {table}.{column} must not be empty.")
            if isinstance(value, str) and _secret_scan_level(value) >= 2:
                raise SecretValueError(
                    "Imported backup contains a secret value; nothing was imported."
                )
        identity = self._row_identity(table, clean)
        if any(
            part is not None and (not isinstance(part, str) or not part)
            for part in identity
        ):
            raise MemoryCoreError(f"Imported {table} row has a bad identity.")
        if table == "memories":
            if clean["status"] not in {
                "proposed", "active", "conflicted", "superseded", "deleted", "rejected"
            }:
                raise MemoryCoreError("Imported memory has an unknown status.")
            if _is_secret_sensitivity(clean["sensitivity"]):
                raise SecretValueError(
                    "Imported backup contains a secret value; nothing was imported."
                )
            sensitivity = _canonical_sensitivity(clean["sensitivity"])
            if sensitivity is None:
                raise MemoryCoreError("Imported memory sensitivity is not allowed.")
            clean["sensitivity"] = sensitivity
            if clean["use_policy"] not in ALLOWED_USE_POLICIES:
                raise MemoryCoreError("Imported memory use policy is not allowed.")
            if clean["sharing_policy"] not in ALLOWED_SHARING_POLICIES:
                raise MemoryCoreError("Imported memory sharing policy is not allowed.")
            if not clean["text"].strip():
                raise MemoryCoreError("Imported memory text must not be empty.")
            if clean["normalized_text"] != normalize_text(clean["text"]):
                raise MemoryCoreError("Imported memory normalized text does not match.")
            structured = _json_loads(clean["structured_json"], None)
            if not isinstance(structured, dict) or _secret_scan_level(structured) >= 2:
                raise MemoryCoreError("Imported memory structured data is invalid.")
        elif table == "sources":
            if _is_secret_sensitivity(clean["sensitivity"]):
                raise SecretValueError(
                    "Imported backup contains a secret value; nothing was imported."
                )
            sensitivity = _canonical_sensitivity(clean["sensitivity"])
            if sensitivity is None:
                raise MemoryCoreError("Imported source sensitivity is not allowed.")
            clean["sensitivity"] = sensitivity
            metadata = _json_loads(clean["metadata_json"], None)
            if not isinstance(metadata, dict) or _secret_scan_level(metadata) >= 2:
                raise MemoryCoreError("Imported source metadata is invalid.")
        elif table == "events":
            expected = normalize_text(clean["exact_text"] or "")
            if clean["normalized_text"] not in {expected, None} or (
                clean["exact_text"] and clean["normalized_text"] != expected
            ):
                raise MemoryCoreError("Imported event normalized text does not match.")
            metadata = _json_loads(clean["metadata_json"], None)
            if not isinstance(metadata, dict) or _secret_scan_level(metadata) >= 2:
                raise MemoryCoreError("Imported event metadata is invalid.")
        elif table == "entities":
            if clean["status"] not in {"active", "merged", "historical", "uncertain"}:
                raise MemoryCoreError("Imported entity has an unknown status.")
            if clean["normalized_name"] != normalize_text(clean["canonical_name"]):
                raise MemoryCoreError("Imported entity normalized name does not match.")
        elif table == "entity_aliases":
            if clean["normalized_alias"] != normalize_text(clean["alias"]):
                raise MemoryCoreError("Imported alias normalized form does not match.")
        elif table == "relations":
            if clean["status"] not in {"active", "inactive", "ended", "historical"}:
                raise MemoryCoreError("Imported relation has an unknown status.")
        elif table == "conflicts":
            if clean["status"] not in {"open", "resolved"}:
                raise MemoryCoreError("Imported conflict has an unknown status.")
        elif table == "memory_proposals":
            if clean["status"] not in {
                "waiting", "deferred", "auto_activated", "approved", "rejected", "reviewed"
            }:
                raise MemoryCoreError("Imported proposal has an unknown status.")
        elif table == "memory_sources":
            if clean["source_role"] not in {"evidence", "origin", "quote"}:
                raise MemoryCoreError("Imported memory source role is not allowed.")
        elif table == "memory_entities":
            if clean["role"] not in {"subject", "object", "mentioned"}:
                raise MemoryCoreError("Imported memory entity role is not allowed.")
        elif table == "memory_indexes":
            if clean["text_index_status"] not in {"indexed", "pending", "failed"}:
                raise MemoryCoreError("Imported index status is not allowed.")
            if clean["vector_index_status"] not in {
                "not_created", "indexed", "pending", "failed"
            }:
                raise MemoryCoreError("Imported vector index status is not allowed.")
        elif table == "sync_operations":
            if (
                clean["operation_type"] != "hard_delete_tombstone"
                or clean["target_type"] != "memory"
            ):
                raise MemoryCoreError("Imported sync operation is not allowed.")
            payload = _json_loads(clean["payload_json"], None)
            if not isinstance(payload, dict) or "text" in payload:
                raise MemoryCoreError("Imported tombstone payload is invalid.")
        return clean

    def _table_columns(self, table: str) -> list[str]:
        return [row[1] for row in self.conn.execute(f"PRAGMA table_info({table})")]

    def _row_identity(self, table: str, row: Mapping[str, Any]) -> tuple[Any, ...]:
        if table == "memory_sources":
            return (
                row.get("memory_id"), row.get("source_id"),
                row.get("event_id"), row.get("source_role"),
            )
        if table == "memory_entities":
            return (row.get("memory_id"), row.get("entity_id"), row.get("role"))
        if table == "conflict_items":
            return (row.get("conflict_id"), row.get("memory_id"))
        if table == "memory_policies":
            return (row.get("policy_key"),)
        if table == "memory_indexes":
            return (row.get("memory_id"),)
        return (row.get("id"),)

    @staticmethod
    def _effective_tombstones(
        tables: Mapping[str, list[dict[str, Any]]], db_tombstones: set[str]
    ) -> set[str]:
        payload_tombstones = {
            row["target_id"]
            for row in tables.get("sync_operations", [])
            if row.get("operation_type") == "hard_delete_tombstone"
            and row.get("target_type") == "memory"
        }
        return db_tombstones | payload_tombstones

    @staticmethod
    def _transform_import_row(
        table: str, row: Mapping[str, Any], tombstones: set[str]
    ) -> dict[str, Any] | None:
        """Return the row as it may enter this database, or None if blocked.

        A tombstoned memory and its dependent rows never come back.
        References *to* a tombstoned memory from a surviving row are
        cleared instead of resurrecting it.  An imported active or
        conflicted memory becomes a proposal awaiting review.
        """

        if table == "memories" and row.get("id") in tombstones:
            return None
        if table in {
            "memory_sources", "memory_entities", "memory_revisions",
            "memory_proposals", "memory_indexes", "conflict_items",
        } and row.get("memory_id") in tombstones:
            return None
        clean = dict(row)
        if table == "memories":
            if clean["status"] in {"active", "conflicted"}:
                clean["status"] = "proposed"
            for field in ("supersedes_memory_id", "superseded_by_memory_id"):
                if clean.get(field) in tombstones:
                    clean[field] = None
        elif table == "relations" and clean.get("source_memory_id") in tombstones:
            clean["source_memory_id"] = None
        elif table == "conflicts" and clean.get("resolution_memory_id") in tombstones:
            clean["resolution_memory_id"] = None
        return clean

    def _validate_import_references(
        self,
        tables: Mapping[str, list[dict[str, Any]]],
        tombstones: set[str],
        *,
        allow_existing: bool,
    ) -> None:
        available: dict[str, set[str]] = {}
        for table in _EXPORT_TABLES:
            ids = {
                self._row_identity(table, row)[0]
                for row in tables[table]
                if self._row_identity(table, row)[0] is not None
            }
            if allow_existing:
                for existing in self.conn.execute(f"SELECT * FROM {table}"):
                    identity = self._row_identity(table, dict(existing))[0]
                    if identity is not None:
                        ids.add(identity)
            available[table] = ids
        references = [
            ("sources", "speaker_entity_id", "entities"),
            ("events", "source_id", "sources"),
            ("events", "speaker_entity_id", "entities"),
            ("entities", "merged_into_entity_id", "entities"),
            ("entity_aliases", "entity_id", "entities"),
            ("entity_aliases", "source_id", "sources"),
            ("memories", "supersedes_memory_id", "memories"),
            ("memories", "superseded_by_memory_id", "memories"),
            ("memory_sources", "memory_id", "memories"),
            ("memory_sources", "source_id", "sources"),
            ("memory_sources", "event_id", "events"),
            ("memory_entities", "memory_id", "memories"),
            ("memory_entities", "entity_id", "entities"),
            ("relations", "from_entity_id", "entities"),
            ("relations", "to_entity_id", "entities"),
            ("relations", "source_memory_id", "memories"),
            ("memory_revisions", "memory_id", "memories"),
            ("conflicts", "resolution_memory_id", "memories"),
            ("conflict_items", "conflict_id", "conflicts"),
            ("conflict_items", "memory_id", "memories"),
            ("memory_proposals", "memory_id", "memories"),
            ("memory_indexes", "memory_id", "memories"),
        ]
        for table, field, target in references:
            for row in tables[table]:
                value = row.get(field)
                if value is None or value in available[target]:
                    continue
                if target == "memories" and value in tombstones:
                    continue
                raise MemoryCoreError(
                    f"Imported {table}.{field} references a missing {target} row; "
                    "nothing was imported."
                )

    def preview_import(
        self, data: Mapping[str, Any], *, signing_key: str | bytes
    ) -> dict[str, Any]:
        """Preview a signed backup merge without changing the database."""

        tables = self._validate_export(data, signing_key)
        tombstones = self._effective_tombstones(tables, self._tombstoned_memory_ids())
        self._validate_import_references(tables, tombstones, allow_existing=True)
        summary: dict[str, dict[str, int]] = {}
        differing: list[dict[str, Any]] = []
        blocked_by_tombstone: list[str] = []
        would_be_proposed = 0
        for table in _EXPORT_TABLES:
            columns = self._table_columns(table)
            existing = {
                self._row_identity(table, dict(row)): dict(row)
                for row in self.conn.execute(f"SELECT * FROM {table}")
            }
            counts = {"new": 0, "identical": 0, "differing": 0, "blocked": 0}
            for incoming in tables[table]:
                transformed = self._transform_import_row(table, incoming, tombstones)
                if transformed is None:
                    counts["blocked"] += 1
                    if table == "memories":
                        blocked_by_tombstone.append(str(incoming.get("id")))
                    continue
                identity = self._row_identity(table, transformed)
                current = existing.get(identity)
                if current is None:
                    counts["new"] += 1
                    if table == "memories" and incoming["status"] in {
                        "active", "conflicted",
                    }:
                        would_be_proposed += 1
                elif all(
                    current.get(column) == transformed.get(column)
                    for column in columns
                ):
                    counts["identical"] += 1
                else:
                    counts["differing"] += 1
                    differing.append({"table": table, "identity": list(identity)})
            summary[table] = counts
        return {
            "tables": summary,
            "differing": differing,
            "blocked_by_tombstone": blocked_by_tombstone,
            "imported_memories_would_be_proposed": would_be_proposed,
            "would_overwrite": False,
        }

    def preview_import_json(
        self, path: str | Path, *, signing_key: str | bytes
    ) -> dict[str, Any]:
        return self.preview_import(
            json.loads(Path(path).read_text(encoding="utf-8")),
            signing_key=signing_key,
        )

    def _run_import_transaction(self, work: Any) -> Any:
        """Run import/merge with foreign keys off, then prove integrity.

        PRAGMA foreign_keys is a no-op inside a transaction, so it is
        switched off before BEGIN and back on only after COMMIT or
        ROLLBACK.  Integrity and foreign-key checks run *before* commit;
        any failure rolls the whole import back.
        """

        if self.conn.in_transaction:
            raise MemoryCoreError("Import cannot start inside another transaction.")
        self.conn.execute("PRAGMA foreign_keys = OFF")
        try:
            if self.conn.execute("PRAGMA foreign_keys").fetchone()[0] != 0:
                raise MemoryCoreError("Could not disable foreign keys for import.")
            self.conn.execute("BEGIN")
            try:
                result = work()
                integrity = self.integrity_check()
                if not integrity["ok"]:
                    raise MemoryCoreError(
                        f"Imported database failed integrity check: {integrity}"
                    )
                self.conn.execute("COMMIT")
            except BaseException:
                if self.conn.in_transaction:
                    self.conn.execute("ROLLBACK")
                raise
            return result
        finally:
            self.conn.execute("PRAGMA foreign_keys = ON")
            if self.conn.execute("PRAGMA foreign_keys").fetchone()[0] != 1:
                raise MemoryCoreError("Foreign keys could not be re-enabled.")

    def _insert_import_rows(
        self,
        tables: Mapping[str, list[dict[str, Any]]],
        tombstones: set[str],
    ) -> dict[str, int]:
        inserted: dict[str, int] = {}
        inserted_proposed: list[str] = []
        for table in _EXPORT_TABLES:
            columns = self._table_columns(table)
            existing = {
                self._row_identity(table, dict(row))
                for row in self.conn.execute(f"SELECT * FROM {table}")
            }
            placeholders = ",".join("?" for _ in columns)
            sql = f"INSERT INTO {table}({','.join(columns)}) VALUES ({placeholders})"
            count = 0
            for incoming in tables[table]:
                transformed = self._transform_import_row(table, incoming, tombstones)
                if transformed is None:
                    continue
                identity = self._row_identity(table, transformed)
                if identity in existing:
                    continue
                self.conn.execute(sql, [transformed.get(column) for column in columns])
                existing.add(identity)
                count += 1
                if table == "memories" and transformed["status"] == "proposed":
                    inserted_proposed.append(transformed["id"])
            inserted[table] = count
        # Every imported proposed memory must be visible in the review
        # inbox, even if the backup carried no waiting proposal for it.
        now = _now()
        for memory_id in inserted_proposed:
            waiting = self.conn.execute(
                """
                SELECT 1 FROM memory_proposals
                WHERE memory_id = ? AND status IN ('waiting', 'deferred')
                """,
                (memory_id,),
            ).fetchone()
            if waiting is None:
                self.conn.execute(
                    """
                    INSERT INTO memory_proposals(
                        id, memory_id, proposal_reason, risk_level, status, created_at
                    ) VALUES (?, ?, 'imported_memory_requires_review', 'review',
                              'waiting', ?)
                    """,
                    (_new_id("proposal"), memory_id, now),
                )
                inserted["memory_proposals"] += 1
        return inserted

    def merge_import(
        self,
        data: Mapping[str, Any],
        *,
        signing_key: str | bytes,
        actor: str = "user",
    ) -> dict[str, Any]:
        """Merge a signed backup without overwriting existing rows.

        Missing rows are inserted, identical rows are skipped, and a row
        with the same identity but different content is reported and
        left alone.  Imported active memories arrive as proposals,
        imported policy/audit rows are refused, and hard-deleted memory
        IDs stay deleted through tombstones.
        """

        self._assert_storage_allowed()
        self._assert_no_secret_values(actor)
        tables = self._validate_export(data, signing_key)
        tombstones = self._effective_tombstones(tables, self._tombstoned_memory_ids())
        self._validate_import_references(tables, tombstones, allow_existing=True)
        preview = self.preview_import(data, signing_key=signing_key)

        def work() -> dict[str, int]:
            inserted = self._insert_import_rows(tables, tombstones)
            self._audit(
                "memory_backup_merged", "memory_database", None, actor,
                {
                    "inserted": inserted,
                    "differing_count": len(preview["differing"]),
                    "blocked_by_tombstone": preview["blocked_by_tombstone"],
                },
            )
            return inserted

        inserted = self._run_import_transaction(work)
        return {"inserted": inserted, "preview": preview, "stats": self.stats()}

    def merge_import_json(
        self, path: str | Path, *, signing_key: str | bytes
    ) -> dict[str, Any]:
        return self.merge_import(
            json.loads(Path(path).read_text(encoding="utf-8")),
            signing_key=signing_key,
        )

    def export_json(self, path: str | Path, *, signing_key: str | bytes) -> Path:
        self._assert_storage_allowed()
        output = Path(path)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(
            json.dumps(
                self.export_data(signing_key=signing_key), ensure_ascii=False, indent=2
            )
            + "\n",
            encoding="utf-8",
        )
        return output

    def import_data(
        self, data: Mapping[str, Any], *, signing_key: str | bytes, actor: str = "user"
    ) -> dict[str, int]:
        self._assert_storage_allowed()
        self._assert_no_secret_values(actor)
        tables = self._validate_export(data, signing_key)
        # Existing policy, audit history and tombstones are this
        # device's own and are preserved; everything else must be empty.
        for table in _EXPORT_TABLES:
            if table == "sync_operations":
                continue
            if self.conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]:
                raise MemoryCoreError("Import requires an empty memory database.")
        tombstones = self._effective_tombstones(tables, self._tombstoned_memory_ids())
        self._validate_import_references(tables, tombstones, allow_existing=False)

        def work() -> dict[str, int]:
            inserted = self._insert_import_rows(tables, tombstones)
            self._audit(
                "memory_imported", "memory_database", None, actor,
                {"inserted": inserted},
            )
            return inserted

        self._run_import_transaction(work)
        return self.stats()

    def import_json(
        self, path: str | Path, *, signing_key: str | bytes
    ) -> dict[str, int]:
        return self.import_data(
            json.loads(Path(path).read_text(encoding="utf-8")),
            signing_key=signing_key,
        )

    def export_markdown(self, path: str | Path) -> Path:
        self._assert_storage_allowed()
        output = Path(path)
        lines = ["# حافظهٔ Protector AI", ""]
        for status, title in [
            ("active", "خاطره‌های فعال"),
            ("proposed", "پیشنهادهای نیازمند تأیید"),
            ("superseded", "نسخه‌های جایگزین‌شده"),
            ("deleted", "حذف‌شده‌های قابل بازیابی"),
        ]:
            memories = self.list_memories(status=status, limit=10000)
            for memory in memories:
                self._assert_no_secret_values(
                    memory["text"], memory["structured"], memory["memory_type"],
                    memory["scope"], memory["sensitivity"],
                )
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
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text("\n".join(lines), encoding="utf-8")
        return output

    def stats(self) -> dict[str, int]:
        return {
            table: self.conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
            for table in _STATS_TABLES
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
