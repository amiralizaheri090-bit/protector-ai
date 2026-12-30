from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(PROJECT_ROOT))

from memory_core import (  # noqa: E402
    ConfirmationRequiredError,
    MemoryCore,
    MemoryCoreError,
    MemoryInput,
    PrivateModeError,
    SecretValueError,
    normalize_text,
)
from memory_core.core import _attach_signature  # noqa: E402

# Explicit test-only signing key; real keys are supplied by the user at
# export/import time and are never stored.
TEST_KEY = "test-signing-key-0123456789abcdef"
WRONG_KEY = "wrong-signing-key-0123456789abcde"


class MemoryCoreTests(unittest.TestCase):
    def setUp(self) -> None:
        self.core = MemoryCore(":memory:")

    def tearDown(self) -> None:
        self.core.close()

    def test_low_risk_direct_user_memory_auto_activates_and_is_reviewable(self) -> None:
        result = self.core.add_memory(
            "کاربر چای کم‌رنگ را ترجیح می‌دهد.",
            memory_type="preference",
            source_kind="direct_user",
            sensitivity="normal",
            confidence=1.0,
        )
        self.assertTrue(result.auto_activated)
        self.assertEqual(result.memory["status"], "active")
        self.assertEqual(result.proposal["status"], "auto_activated")
        self.assertEqual(len(self.core.list_review_inbox()), 1)
        self.assertEqual(len(self.core.search("چای کم رنگ")), 1)

        self.core.mark_auto_reviewed(result.proposal["id"])
        self.assertEqual(self.core.list_review_inbox(), [])

    def test_sensitive_memory_waits_for_confirmation(self) -> None:
        result = self.core.add_memory(
            "اطلاعات سلامتی نمونه فقط در دامنهٔ سلامت استفاده شود.",
            memory_type="health_note",
            scope="health",
            sensitivity="health",
            confidence=1.0,
        )
        self.assertFalse(result.auto_activated)
        self.assertIn("sensitive_health", result.confirmation_reasons)
        self.assertEqual(self.core.search("اطلاعات سلامتی نمونه"), [])

        approved = self.core.approve_proposal(result.proposal["id"])
        self.assertEqual(approved["status"], "active")
        self.assertEqual(len(self.core.search("اطلاعات سلامتی نمونه", scope="health")), 1)

    def test_system_inference_and_uncertainty_require_confirmation(self) -> None:
        inference = self.core.add_memory(
            "سیستم حدس می‌زند کاربر امروز خسته است.",
            source_kind="system_inference",
            confidence=0.95,
        )
        uncertain = self.core.add_memory(
            "شاید یک انتخاب فنی بعداً عوض شود.",
            source_kind="direct_user",
            confidence=None,
        )
        self.assertFalse(inference.auto_activated)
        self.assertFalse(uncertain.auto_activated)
        self.assertIn("source_system_inference", inference.confirmation_reasons)
        self.assertIn("confidence_unknown", uncertain.confirmation_reasons)

    def test_secret_value_is_rejected_before_storage(self) -> None:
        with self.assertRaises(SecretValueError):
            self.core.add_memory("رمز نمونه: do-not-store-this-value")
        with self.assertRaises(SecretValueError):
            self.core.propose_memory(
                MemoryInput(
                    text="جای نگه‌داری امن مشخص است.",
                    structured={"password": "do-not-store-this-value"},
                )
            )
        self.assertEqual(self.core.stats()["memories"], 0)
        exported = json.dumps(self.core.export_data(signing_key=TEST_KEY))
        self.assertNotIn("do-not-store-this-value", exported)
        self.assertNotIn(TEST_KEY, exported)

    def test_exact_name_is_preserved_and_search_ignores_diacritics_and_variants(self) -> None:
        entity = self.core.add_entity(
            "مِهدی نمونه",
            pronunciation="مِهدی نمونه",
            aliases=["مهدي نمونه"],
        )
        result = self.core.add_memory(
            "نام دقیق مِهدی نمونه با عدد ۱۲۳ حفظ می‌شود.",
            entity_ids=[entity["id"]],
        )
        self.assertIn("مِهدی", result.memory["text"])
        self.assertEqual(self.core.find_entities("مهدی نمونه")[0]["canonical_name"], "مِهدی نمونه")
        self.assertEqual(len(self.core.search("مهدي نمونه 123")), 1)
        self.assertEqual(normalize_text("می‌خواهم كتاب ۴۵۶"), "می خواهم کتاب 456")

    def test_duplicate_does_not_create_second_memory(self) -> None:
        first = self.core.add_memory("رنگ مورد علاقهٔ نمونه آبی است.", memory_type="preference")
        second = self.core.add_memory("رنگ مورد علاقهٔ نمونه آبی است.", memory_type="preference")
        self.assertTrue(second.duplicate)
        self.assertEqual(first.memory["id"], second.memory["id"])
        self.assertEqual(self.core.stats()["memories"], 1)

    def test_revision_supersedes_old_memory(self) -> None:
        old = self.core.add_memory(
            "وضعیت پروژهٔ نمونه در مرحلهٔ طراحی است.",
            structured={"subject_key": "sample-project", "predicate": "stage", "value": "design"},
        )
        revised = self.core.revise_memory(
            old.memory["id"],
            "وضعیت پروژهٔ نمونه در مرحلهٔ ساخت است.",
            structured={"subject_key": "sample-project", "predicate": "stage", "value": "build"},
        )
        self.assertTrue(revised.auto_activated)
        self.assertEqual(self.core.get_memory(old.memory["id"])["status"], "superseded")
        self.assertEqual(
            [item["id"] for item in self.core.search("وضعیت پروژه نمونه")],
            [revised.memory["id"]],
        )

    def test_conflict_is_visible_and_resolution_does_not_guess(self) -> None:
        first = self.core.add_memory(
            "شهر نمونه تهران است.",
            structured={"subject_key": "sample-city", "predicate": "name", "value": "تهران"},
        )
        second = self.core.add_memory(
            "شهر نمونه تبریز است.",
            structured={"subject_key": "sample-city", "predicate": "name", "value": "تبریز"},
        )
        self.assertFalse(second.auto_activated)
        self.assertIn("conflict", second.confirmation_reasons)
        conflicts = self.core.list_conflicts()
        self.assertEqual(len(conflicts), 1)
        self.assertEqual(
            {item["id"] for item in conflicts[0]["memories"]},
            {first.memory["id"], second.memory["id"]},
        )
        active = self.core.search("شهر نمونه")
        self.assertEqual(active[0]["open_conflict_ids"], [conflicts[0]["id"]])

        self.core.resolve_conflict(conflicts[0]["id"], second.memory["id"])
        self.assertEqual(self.core.get_memory(first.memory["id"])["status"], "superseded")
        self.assertEqual(self.core.get_memory(second.memory["id"])["status"], "active")
        self.assertEqual(self.core.list_conflicts(), [])

    def test_soft_delete_restore_and_hard_delete_remove_from_search(self) -> None:
        result = self.core.add_memory("واژهٔ یکتای آزمون حذف در حافظه است.")
        memory_id = result.memory["id"]
        self.assertEqual(len(self.core.search("یکتای آزمون حذف")), 1)

        self.core.soft_delete(memory_id)
        self.assertEqual(self.core.search("یکتای آزمون حذف"), [])
        self.core.restore(memory_id)
        self.assertEqual(len(self.core.search("یکتای آزمون حذف")), 1)

        self.core.hard_delete(memory_id)
        self.assertEqual(self.core.search("یکتای آزمون حذف"), [])
        self.assertTrue(self.core.integrity_check()["ok"])
        with self.assertRaises(Exception):
            self.core.get_memory(memory_id)

    def test_sensitive_scope_does_not_leak_into_other_context(self) -> None:
        health = self.core.add_memory(
            "برنامهٔ نمونهٔ سلامت برای پیگیری هفتگی است.",
            scope="health",
            sensitivity="health",
        )
        self.core.approve_proposal(health.proposal["id"])
        finance = self.core.add_memory(
            "برنامهٔ نمونهٔ مالی برای پیگیری ماهانه است.",
            scope="finance",
            sensitivity="finance",
        )
        self.core.approve_proposal(finance.proposal["id"])

        health_context = self.core.retrieve_context("برنامه نمونه پیگیری", scope="health")
        self.assertEqual([item["scope"] for item in health_context], ["health"])
        global_context = self.core.retrieve_context("برنامه نمونه پیگیری", scope="global")
        self.assertEqual(global_context, [])

    def test_similar_entities_stay_separate_and_merge_is_reversible(self) -> None:
        first = self.core.add_entity("مهدی نمونهٔ اول", description="شخص ساختگی اول")
        second = self.core.add_entity("مهدی نمونهٔ دوم", description="شخص ساختگی دوم")
        self.assertNotEqual(first["id"], second["id"])
        self.assertEqual(self.core.find_entities("مهدی نمونهٔ اول")[0]["id"], first["id"])

        with self.assertRaises(ConfirmationRequiredError):
            self.core.merge_entities(first["id"], second["id"])

        memory = self.core.add_memory(
            "مهدی نمونهٔ اول در آزمون موجودیت حضور دارد.",
            entity_ids=[first["id"]],
        )
        self.core.merge_entities(first["id"], second["id"], confirmed=True)
        self.assertEqual(self.core.get_memory(memory.memory["id"])["entity_ids"], [second["id"]])
        self.core.split_entity(first["id"])
        self.assertEqual(self.core.get_entity(first["id"])["status"], "active")
        self.assertEqual(self.core.get_memory(memory.memory["id"])["entity_ids"], [first["id"]])

    def test_export_import_round_trip_preserves_counts_status_and_conflicts(self) -> None:
        source = self.core.add_source("user_message", title="پیام نمونه")
        event = self.core.add_event(
            "message",
            exact_text="متن دقیق پیام نمونه",
            source_id=source["id"],
        )
        first = self.core.add_memory(
            "مقدار نمونه یک است.",
            source_id=source["id"],
            event_id=event["id"],
            structured={"subject_key": "sample", "predicate": "value", "value": 1},
        )
        second = self.core.add_memory(
            "مقدار نمونه دو است.",
            structured={"subject_key": "sample", "predicate": "value", "value": 2},
        )
        self.assertFalse(second.auto_activated)
        exported = self.core.export_data(signing_key=TEST_KEY)

        with tempfile.TemporaryDirectory() as directory:
            export_path = Path(directory) / "memory.json"
            markdown_path = Path(directory) / "memory.md"
            self.core.export_json(export_path, signing_key=TEST_KEY)
            self.core.export_markdown(markdown_path)
            self.assertIn("مقدار نمونه یک است", markdown_path.read_text(encoding="utf-8"))
            self.assertNotIn(TEST_KEY, export_path.read_text(encoding="utf-8"))

            imported = MemoryCore(":memory:")
            try:
                counts = imported.import_json(export_path, signing_key=TEST_KEY)
                self.assertEqual(counts["memories"], exported["counts"]["memories"])
                # Imported memories never arrive active: the formerly
                # active one waits in the review inbox for approval.
                self.assertEqual(imported.get_memory(first.memory["id"])["status"], "proposed")
                self.assertEqual(imported.get_memory(second.memory["id"])["status"], "proposed")
                self.assertEqual(len(imported.list_conflicts()), 1)
                self.assertTrue(imported.integrity_check()["ok"])
                self.assertEqual(
                    imported.conn.execute("PRAGMA foreign_keys").fetchone()[0], 1
                )
                waiting = [
                    item
                    for item in imported.list_review_inbox(include_auto=False)
                    if item["memory_id"] == first.memory["id"]
                ]
                self.assertEqual(len(waiting), 1)
                approved = imported.approve_proposal(waiting[0]["id"])
                self.assertEqual(approved["status"], "active")
            finally:
                imported.close()

    def test_auto_learning_pause_forces_review(self) -> None:
        self.core.set_auto_learning(False)
        result = self.core.add_memory("ترجیح نمونه در حالت توقف یادگیری ثبت می‌شود.")
        self.assertFalse(result.auto_activated)
        self.assertIn("auto_learning_disabled", result.confirmation_reasons)

    def test_fictional_memory_is_separate_from_fact(self) -> None:
        result = self.core.add_memory(
            "در داستان نمونه، شهر خیالی روی ابرها ساخته شده است.",
            memory_type="fact",
            scope="story",
            fictional=True,
        )
        self.assertEqual(result.memory["memory_type"], "fictional")
        self.assertEqual(result.memory["scope"], "story")

    def test_expired_memory_is_not_current_context(self) -> None:
        self.core.add_memory(
            "وضعیت موقت نمونه تمام شده است.",
            valid_until="2020-01-01T00:00:00Z",
        )
        self.assertEqual(self.core.search("وضعیت موقت نمونه"), [])
        self.assertEqual(len(self.core.search("وضعیت موقت نمونه", include_old=True)), 1)

    def test_packaged_schema_matches_documented_schema(self) -> None:
        packaged = (PROJECT_ROOT / "memory_core" / "schema.sql").read_bytes()
        documented = (PROJECT_ROOT / "docs" / "memory-core-schema.sql").read_bytes()
        self.assertEqual(packaged, documented)

    def test_private_mode_is_a_hard_storage_boundary(self) -> None:
        self.core.set_private_mode(True)
        with self.assertRaises(PrivateModeError):
            self.core.add_memory("این متن در حالت خصوصی نباید ذخیره شود.")
        with self.assertRaises(PrivateModeError):
            self.core.add_event("message", exact_text="متن خصوصی نمونه")
        self.assertEqual(self.core.stats()["memories"], 0)
        self.assertEqual(self.core.stats()["events"], 0)
        self.core.set_private_mode(False)
        self.assertTrue(self.core.add_memory("بعد از خاموش شدن حالت خصوصی ذخیره می‌شود.").auto_activated)

    def test_explain_memory_keeps_provenance_separate(self) -> None:
        entity = self.core.add_entity("شخص نمونهٔ منبع")
        source = self.core.add_source("user_message", title="پیام ساختگی")
        event = self.core.add_event(
            "message", exact_text="متن دقیق ساختگی", source_id=source["id"]
        )
        result = self.core.add_memory(
            "شخص نمونهٔ منبع در آزمون توضیح حضور دارد.",
            entity_ids=[entity["id"]],
            source_id=source["id"],
            event_id=event["id"],
            quote_text="متن دقیق ساختگی",
        )
        explanation = self.core.explain_memory(result.memory["id"])
        self.assertEqual(explanation["sources"][0]["event_exact_text"], "متن دقیق ساختگی")
        self.assertEqual(explanation["entities"][0]["canonical_name"], "شخص نمونهٔ منبع")
        self.assertEqual(explanation["why_stored"], "low_risk_direct_user")
        self.assertTrue(explanation["currently_usable"])

    def test_backup_preview_merge_checksum_and_tombstone(self) -> None:
        kept = self.core.add_memory("خاطرهٔ مشترک پشتیبان نمونه است.")
        removed = self.core.add_memory("خاطرهٔ حذف کامل نباید برگردد.")
        backup = self.core.export_data(signing_key=TEST_KEY)
        self.assertEqual(backup["format_version"], 3)
        self.assertIn("checksum_sha256", backup)
        self.assertEqual(backup["signature_algorithm"], "HMAC-SHA256")
        self.assertIn("signature_hmac_sha256", backup)
        self.assertNotIn("memory_policies", backup["tables"])
        self.assertNotIn("audit_log", backup["tables"])

        target = MemoryCore(":memory:")
        try:
            target.add_memory("خاطرهٔ فعلی دستگاه مقصد نمونه است.")
            preview = target.preview_import(backup, signing_key=TEST_KEY)
            self.assertFalse(preview["would_overwrite"])
            self.assertEqual(preview["tables"]["memories"]["new"], 2)
            self.assertEqual(preview["imported_memories_would_be_proposed"], 2)
            merged = target.merge_import(backup, signing_key=TEST_KEY)
            self.assertEqual(merged["inserted"]["memories"], 2)
            self.assertEqual(target.get_memory(kept.memory["id"])["text"], kept.memory["text"])
            # Merged memories arrive proposed, not active.
            self.assertEqual(target.get_memory(kept.memory["id"])["status"], "proposed")
            self.assertEqual(
                target.conn.execute("PRAGMA foreign_keys").fetchone()[0], 1
            )
            again = target.merge_import(backup, signing_key=TEST_KEY)
            self.assertEqual(again["inserted"]["memories"], 0)
        finally:
            target.close()

        self.core.hard_delete(removed.memory["id"])
        preview = self.core.preview_import(backup, signing_key=TEST_KEY)
        self.assertEqual(preview["blocked_by_tombstone"], [removed.memory["id"]])
        merged = self.core.merge_import(backup, signing_key=TEST_KEY)
        self.assertEqual(merged["inserted"]["memories"], 0)
        with self.assertRaises(Exception):
            self.core.get_memory(removed.memory["id"])

        damaged = json.loads(json.dumps(backup))
        damaged["tables"]["memories"][0]["text"] = "متن دست‌کاری‌شده"
        with self.assertRaises(MemoryCoreError):
            self.core.preview_import(damaged, signing_key=TEST_KEY)

    def test_merge_never_overwrites_differing_row(self) -> None:
        original = self.core.add_memory("نسخهٔ فعلی حافظه نمونه است.")
        backup = self.core.export_data(signing_key=TEST_KEY)
        # A legitimately signed backup from another device may carry a
        # different row with the same identity; merge must not overwrite.
        backup["tables"]["memories"][0]["text"] = "نسخهٔ متفاوت پشتیبان است."
        backup["tables"]["memories"][0]["normalized_text"] = normalize_text(
            "نسخهٔ متفاوت پشتیبان است."
        )
        _attach_signature(backup, TEST_KEY)
        preview = self.core.preview_import(backup, signing_key=TEST_KEY)
        self.assertEqual(preview["tables"]["memories"]["differing"], 1)
        self.core.merge_import(backup, signing_key=TEST_KEY)
        self.assertEqual(self.core.get_memory(original.memory["id"])["text"], "نسخهٔ فعلی حافظه نمونه است.")

    def test_entity_split_restores_relation_direction(self) -> None:
        first = self.core.add_entity("موجودیت جهت اول")
        second = self.core.add_entity("موجودیت جهت دوم")
        third = self.core.add_entity("موجودیت جهت سوم")
        relation = self.core.add_relation(first["id"], "sample_link", third["id"])
        self.core.merge_entities(first["id"], second["id"], confirmed=True)
        merged_relation = self.core.conn.execute(
            "SELECT * FROM relations WHERE id = ?", (relation["id"],)
        ).fetchone()
        self.assertEqual(merged_relation["from_entity_id"], second["id"])
        self.core.split_entity(first["id"])
        restored = self.core.conn.execute(
            "SELECT * FROM relations WHERE id = ?", (relation["id"],)
        ).fetchone()
        self.assertEqual(restored["from_entity_id"], first["id"])
        self.assertEqual(restored["to_entity_id"], third["id"])


    def test_private_mode_closes_every_write_path(self) -> None:
        entity = self.core.add_entity("موجودیت خصوصی نمونه")
        other = self.core.add_entity("موجودیت دوم خصوصی")
        third = self.core.add_entity("موجودیت سوم خصوصی")
        self.core.add_relation(entity["id"], "sample_link", other["id"])
        active = self.core.add_memory("خاطرهٔ فعال پیش از حالت خصوصی است.")
        sensitive = self.core.add_memory(
            "اطلاعات سلامتی پیش از حالت خصوصی است.",
            scope="health",
            sensitivity="health",
        )
        first = self.core.add_memory(
            "مقدار تعارض خصوصی یک است.",
            structured={"subject_key": "private-conflict", "predicate": "v", "value": 1},
        )
        self.core.add_memory(
            "مقدار تعارض خصوصی دو است.",
            structured={"subject_key": "private-conflict", "predicate": "v", "value": 2},
        )
        conflict = self.core.list_conflicts()[0]
        deleted = self.core.add_memory("خاطرهٔ حذف نرم پیش از حالت خصوصی است.")
        self.core.soft_delete(deleted.memory["id"])
        self.core.merge_entities(third["id"], other["id"], confirmed=True)
        backup = self.core.export_data(signing_key=TEST_KEY)
        stats_before = self.core.stats()

        self.core.set_private_mode(True)
        # Turning it on again is a no-op, not a write.
        self.core.set_private_mode(True)
        attempts = [
            lambda: self.core.add_memory("نباید ذخیره شود."),
            lambda: self.core.add_source("user_message", title="نباید ذخیره شود"),
            lambda: self.core.add_event("message", exact_text="نباید ذخیره شود"),
            lambda: self.core.add_entity("موجودیت نباید ساخته شود"),
            lambda: self.core.add_alias(entity["id"], "لقب نباید ساخته شود"),
            lambda: self.core.add_relation(entity["id"], "link", other["id"]),
            lambda: self.core.merge_entities(entity["id"], other["id"], confirmed=True),
            lambda: self.core.split_entity(third["id"]),
            lambda: self.core.approve_proposal(sensitive.proposal["id"]),
            lambda: self.core.reject_proposal(sensitive.proposal["id"]),
            lambda: self.core.defer_proposal(sensitive.proposal["id"]),
            lambda: self.core.mark_auto_reviewed(active.proposal["id"]),
            lambda: self.core.revise_memory(active.memory["id"], "متن تازه نباید ذخیره شود."),
            lambda: self.core.resolve_conflict(conflict["id"], first.memory["id"]),
            lambda: self.core.soft_delete(active.memory["id"]),
            lambda: self.core.restore(deleted.memory["id"]),
            lambda: self.core.hard_delete(active.memory["id"]),
            lambda: self.core.set_auto_learning(False),
            lambda: self.core.set_policy("auto_learning", "disabled"),
            lambda: self.core.import_data(backup, signing_key=TEST_KEY),
            lambda: self.core.merge_import(backup, signing_key=TEST_KEY),
        ]
        for attempt in attempts:
            with self.assertRaises(PrivateModeError):
                attempt()
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaises(PrivateModeError):
                self.core.export_json(
                    Path(directory) / "x.json", signing_key=TEST_KEY
                )
            with self.assertRaises(PrivateModeError):
                self.core.export_markdown(Path(directory) / "x.md")
            self.assertEqual(list(Path(directory).iterdir()), [])
        # Reads work but record nothing: no audit rows, no last-used.
        audit_before = self.core.stats()["audit_log"]
        self.assertTrue(self.core.search("خاطره فعال", record_use=True))
        self.assertTrue(self.core.retrieve_context("خاطره فعال"))
        self.assertEqual(self.core.stats()["audit_log"], audit_before)
        self.assertIsNone(self.core.get_memory(active.memory["id"])["last_used_at"])
        # Preview is read-only and stays available with the key.
        self.core.preview_import(backup, signing_key=TEST_KEY)
        stats_after = self.core.stats()
        for table, count in stats_before.items():
            if table in {"audit_log", "memory_policies"}:
                continue
            self.assertEqual(stats_after[table], count, table)
        self.core.set_private_mode(False)
        self.assertTrue(
            self.core.add_memory("بعد از خاموش شدن حالت خصوصی ذخیره می‌شود.").auto_activated
        )

    def test_secret_scan_covers_every_field(self) -> None:
        entity = self.core.add_entity("موجودیت اسکن نمونه")
        other = self.core.add_entity("موجودیت اسکن دوم")
        definite_attempts = [
            lambda: self.core.add_memory(
                "متن سالم نمونه است.", quote_text="api_key=abcd1234efgh"
            ),
            lambda: self.core.add_memory(
                "متن سالم نمونه است.",
                structured={"nested": {"items": ["Bearer abcdefgh12345678"]}},
            ),
            lambda: self.core.add_memory(
                "متن سالم نمونه است.", structured={"apiKey": "abcd1234efgh"}
            ),
            lambda: self.core.add_memory(
                "متن سالم نمونه است.", structured={"my_password": "abcd1234"}
            ),
            lambda: self.core.add_memory("رمز من abc12345 است."),
            lambda: self.core.add_memory("password hunter2"),
            lambda: self.core.add_source(
                "user_message", title="token: abcd1234efgh"
            ),
            lambda: self.core.add_source(
                "web", uri="https://example.invalid/cb?access_token=abcd1234efgh"
            ),
            lambda: self.core.add_source(
                "web", uri="https://user:abcd1234@example.invalid/"
            ),
            lambda: self.core.add_source(
                "user_message", metadata={"refresh-token": "abcd1234efgh"}
            ),
            lambda: self.core.add_event(
                "message", metadata={"nested": {"secret": "abcd1234"}}
            ),
            lambda: self.core.add_entity(
                "موجودیت تازه", description="Bearer abcdefgh12345678"
            ),
            lambda: self.core.add_entity("موجودیت تازه", aliases=["رمز: abcd1234"]),
            lambda: self.core.add_alias(entity["id"], "توکن: abcd1234efgh"),
            lambda: self.core.add_relation(
                entity["id"], "password=abcd1234", other["id"]
            ),
        ]
        for attempt in definite_attempts:
            with self.assertRaises(SecretValueError):
                attempt()
        self.assertEqual(self.core.stats()["memories"], 0)
        self.assertEqual(self.core.stats()["sources"], 0)
        self.assertEqual(self.core.stats()["events"], 0)
        self.assertEqual(self.core.stats()["entities"], 2)
        self.assertEqual(self.core.stats()["relations"], 0)

        # Well-known credential shapes are refused wherever they appear.
        for sample in (
            "کلید نمونه sk-abcdefgh12345678 در متن است.",
            "نشانه ghp_abcdefgh1234567890abcd در متن است.",
            "نشانه AKIAIOSFODNN7EXAMPLE در متن است.",
        ):
            with self.assertRaises(SecretValueError):
                self.core.add_memory(sample)
        self.assertEqual(self.core.stats()["memories"], 0)

    def test_suspicious_secret_reference_and_unknown_sensitivity_go_to_review(self) -> None:
        location = self.core.add_memory("جای رمز در خزانهٔ امن مشخص است.")
        self.assertFalse(location.auto_activated)
        self.assertIn("possible_secret_reference", location.confirmation_reasons)
        self.assertEqual(self.core.search("جای رمز خزانه"), [])

        structured = self.core.add_memory(
            "محل نگه‌داری امن مشخص است.",
            structured={"password_location": "vault"},
        )
        self.assertFalse(structured.auto_activated)
        self.assertIn("possible_secret_reference", structured.confirmation_reasons)

        unknown = self.core.add_memory(
            "برچسب حساسیت ناشناخته نمونه است.", sensitivity="invented_label"
        )
        self.assertFalse(unknown.auto_activated)
        self.assertIn("unknown_sensitivity", unknown.confirmation_reasons)
        self.assertEqual(unknown.memory["sensitivity"], "sensitive")

        spaced = self.core.add_memory(
            "اطلاعات سلامتی با فاصلهٔ اضافی نمونه است.",
            scope="health",
            sensitivity=" health ",
        )
        self.assertFalse(spaced.auto_activated)
        self.assertEqual(spaced.memory["sensitivity"], "health")

        with self.assertRaises(SecretValueError):
            self.core.add_memory("متن نمونه است.", sensitivity="secret")
        with self.assertRaises(SecretValueError):
            self.core.add_memory("متن نمونه است.", sensitivity="top_secret")

        sharing = self.core.add_memory(
            "اشتراک عمومی نمونه است.", sharing_policy="public"
        )
        self.assertFalse(sharing.auto_activated)
        self.assertIn("sharing_not_private", sharing.confirmation_reasons)

    def test_import_requires_mandatory_signed_checksum(self) -> None:
        self.core.add_memory("خاطرهٔ پشتیبان امضاشده نمونه است.")
        backup = self.core.export_data(signing_key=TEST_KEY)
        target = MemoryCore(":memory:")
        try:
            with self.assertRaises(MemoryCoreError):
                target.import_data(backup, signing_key=WRONG_KEY)
            with self.assertRaises(MemoryCoreError):
                target.import_data(backup, signing_key="short")
            unsigned = json.loads(json.dumps(backup))
            unsigned.pop("signature_hmac_sha256")
            unsigned.pop("signature_algorithm")
            with self.assertRaises(MemoryCoreError):
                target.import_data(unsigned, signing_key=TEST_KEY)
            no_checksum = json.loads(json.dumps(backup))
            no_checksum.pop("checksum_sha256")
            with self.assertRaises(MemoryCoreError):
                target.import_data(no_checksum, signing_key=TEST_KEY)
            old_format = json.loads(json.dumps(backup))
            old_format["format_version"] = 2
            with self.assertRaises(MemoryCoreError):
                target.import_data(old_format, signing_key=TEST_KEY)
            tampered = json.loads(json.dumps(backup))
            tampered["counts"]["memories"] = 99
            with self.assertRaises(MemoryCoreError):
                target.preview_import(tampered, signing_key=TEST_KEY)
            self.assertEqual(target.stats()["memories"], 0)
            self.assertEqual(
                target.conn.execute("PRAGMA foreign_keys").fetchone()[0], 1
            )
            # The same backup with the right key imports, proposed.
            target.import_data(backup, signing_key=TEST_KEY)
            self.assertEqual(target.list_memories()[0]["status"], "proposed")
        finally:
            target.close()

    def test_import_rejects_policy_audit_secret_and_dangling_rows(self) -> None:
        kept = self.core.add_memory("خاطرهٔ سالم پشتیبان نمونه است.")
        backup = self.core.export_data(signing_key=TEST_KEY)

        def signed(mutator) -> dict:
            payload = json.loads(json.dumps(backup))
            mutator(payload)
            payload["counts"] = {
                table: len(payload["tables"].get(table, []))
                for table in payload["counts"]
            }
            return _attach_signature(payload, TEST_KEY)

        policy = signed(
            lambda p: p["tables"].update(
                {
                    "memory_policies": [
                        {
                            "id": "policy-x",
                            "policy_key": "private_mode",
                            "policy_value": "disabled",
                            "updated_at": "2026-12-29T00:00:00Z",
                        }
                    ]
                }
            )
        )
        audit = signed(
            lambda p: p["tables"].update(
                {
                    "audit_log": [
                        {
                            "id": "audit-x",
                            "action": "forged",
                            "target_type": "memory",
                            "target_id": None,
                            "actor": "user",
                            "details_json": "{}",
                            "created_at": "2026-12-29T00:00:00Z",
                        }
                    ]
                }
            )
        )
        secret = signed(
            lambda p: p["tables"]["memories"][0].update(
                {
                    "text": "رمز نمونه: abcd1234efgh",
                    "normalized_text": normalize_text("رمز نمونه: abcd1234efgh"),
                }
            )
        )
        dangling = signed(
            lambda p: p["tables"]["memories"][0].update(
                {"supersedes_memory_id": "memory_missing"}
            )
        )
        unknown_column = signed(
            lambda p: p["tables"]["memories"][0].update({"surprise": "x"})
        )
        unknown_sensitivity = signed(
            lambda p: p["tables"]["memories"][0].update(
                {"sensitivity": "invented_label"}
            )
        )
        for payload in (policy, audit, secret, dangling, unknown_column, unknown_sensitivity):
            target = MemoryCore(":memory:")
            try:
                with self.assertRaises(MemoryCoreError):
                    target.import_data(payload, signing_key=TEST_KEY)
                self.assertEqual(target.stats()["memories"], 0)
                self.assertFalse(target.private_mode_enabled)
                self.assertEqual(
                    target.conn.execute("PRAGMA foreign_keys").fetchone()[0], 1
                )
            finally:
                target.close()
        self.assertEqual(self.core.get_memory(kept.memory["id"])["status"], "active")

    def test_tombstone_blocks_import_merge_and_dependent_rows(self) -> None:
        removed = self.core.add_memory("تنها خاطرهٔ حذف کامل نمونه است.")
        backup = self.core.export_data(signing_key=TEST_KEY)
        self.core.hard_delete(removed.memory["id"])
        # The database now looks empty, but its tombstone must stop the
        # old backup from resurrecting the memory through import.
        counts = self.core.import_data(backup, signing_key=TEST_KEY)
        self.assertEqual(counts["memories"], 0)
        with self.assertRaises(MemoryCoreError):
            self.core.get_memory(removed.memory["id"])
        with self.assertRaises(MemoryCoreError):
            self.core.restore(removed.memory["id"])
        self.assertEqual(
            self.core.conn.execute("PRAGMA foreign_keys").fetchone()[0], 1
        )

        # A backup carrying both a memory and its own tombstone, plus a
        # dependent row for a tombstoned memory, imports neither.
        source = MemoryCore(":memory:")
        try:
            kept = source.add_memory("خاطرهٔ ماندگار نمونه است.")
            gone = source.add_memory("خاطرهٔ نشانهٔ حذف نمونه است.")
            payload = source.export_data(signing_key=TEST_KEY)
            payload["tables"]["sync_operations"].append(
                {
                    "id": "sync-test-tombstone",
                    "device_id": "local",
                    "operation_type": "hard_delete_tombstone",
                    "target_type": "memory",
                    "target_id": gone.memory["id"],
                    "payload_json": '{"text_stored": false}',
                    "base_version": None,
                    "created_at": "2026-12-29T00:00:00Z",
                    "applied_at": "2026-12-29T00:00:00Z",
                }
            )
            payload["counts"]["sync_operations"] += 1
            _attach_signature(payload, TEST_KEY)
            target = MemoryCore(":memory:")
            try:
                preview = target.preview_import(payload, signing_key=TEST_KEY)
                self.assertEqual(preview["blocked_by_tombstone"], [gone.memory["id"]])
                target.merge_import(payload, signing_key=TEST_KEY)
                self.assertEqual(target.get_memory(kept.memory["id"])["status"], "proposed")
                with self.assertRaises(MemoryCoreError):
                    target.get_memory(gone.memory["id"])
                # Kept memory's imported proposal plus its new waiting
                # review proposal; the tombstoned memory's proposal is
                # blocked with it.
                self.assertEqual(target.stats()["memory_proposals"], 2)
                waiting = target.list_review_inbox(include_auto=False)
                self.assertEqual([item["memory_id"] for item in waiting], [kept.memory["id"]])
                self.assertTrue(target.integrity_check()["ok"])
                self.assertEqual(
                    target.conn.execute("PRAGMA foreign_keys").fetchone()[0], 1
                )
            finally:
                target.close()
        finally:
            source.close()

    def test_failed_import_rolls_back_and_restores_foreign_keys(self) -> None:
        self.core.add_memory("خاطرهٔ برگشت تراکنش نمونه است.")
        self.core.add_entity("موجودیت برگشت نمونه", aliases=["لقب برگشت"])
        backup = self.core.export_data(signing_key=TEST_KEY)
        alias = dict(backup["tables"]["entity_aliases"][0])
        alias["id"] = "alias-duplicate-test"
        backup["tables"]["entity_aliases"].append(alias)
        backup["counts"]["entity_aliases"] += 1
        _attach_signature(backup, TEST_KEY)
        target = MemoryCore(":memory:")
        try:
            with self.assertRaises(MemoryCoreError):
                target.import_data(backup, signing_key=TEST_KEY)
            self.assertEqual(target.stats()["memories"], 0)
            self.assertEqual(target.stats()["entities"], 0)
            self.assertEqual(
                target.conn.execute("PRAGMA foreign_keys").fetchone()[0], 1
            )
            # A failure inside the import transaction itself rolls back
            # rows already inserted and still restores foreign_keys.
            def failing_work() -> None:
                target.conn.execute(
                    "INSERT INTO entities(id, entity_type, canonical_name, "
                    "normalized_name, status, created_at, updated_at) VALUES "
                    "('entity-rollback', 'person', 'برگشت', 'برگشت', 'active', "
                    "'2026-12-29T00:00:00Z', '2026-12-29T00:00:00Z')"
                )
                raise MemoryCoreError("simulated mid-import failure")

            with self.assertRaises(MemoryCoreError):
                target._run_import_transaction(failing_work)
            self.assertEqual(target.stats()["entities"], 0)
            self.assertEqual(
                target.conn.execute("PRAGMA foreign_keys").fetchone()[0], 1
            )
            self.assertTrue(target.integrity_check()["ok"])
        finally:
            target.close()

    def test_cli_signed_export_import_uses_env_key(self) -> None:
        import os

        with tempfile.TemporaryDirectory() as directory:
            db_path = Path(directory) / "cli.db"
            export_path = Path(directory) / "backup.json"
            env = {**os.environ, "PROTECTOR_MEMORY_EXPORT_KEY": TEST_KEY}
            demo = subprocess.run(
                [sys.executable, "-m", "memory_core", "--db", str(db_path), "demo"],
                cwd=PROJECT_ROOT, text=True, capture_output=True, check=False, env=env,
            )
            self.assertEqual(demo.returncode, 0, demo.stderr)
            exported = subprocess.run(
                [
                    sys.executable, "-m", "memory_core", "--db", str(db_path),
                    "export-json", str(export_path),
                ],
                cwd=PROJECT_ROOT, text=True, capture_output=True, check=False, env=env,
            )
            self.assertEqual(exported.returncode, 0, exported.stderr)
            self.assertNotIn(TEST_KEY, export_path.read_text(encoding="utf-8"))

            target_db = Path(directory) / "target.db"
            no_key_env = {
                key: value
                for key, value in os.environ.items()
                if key != "PROTECTOR_MEMORY_EXPORT_KEY"
            }
            refused = subprocess.run(
                [
                    sys.executable, "-m", "memory_core", "--db", str(target_db),
                    "import-json", str(export_path),
                ],
                cwd=PROJECT_ROOT, text=True, capture_output=True, check=False,
                env=no_key_env,
            )
            self.assertEqual(refused.returncode, 1)
            imported = subprocess.run(
                [
                    sys.executable, "-m", "memory_core", "--db", str(target_db),
                    "import-json", str(export_path),
                ],
                cwd=PROJECT_ROOT, text=True, capture_output=True, check=False, env=env,
            )
            self.assertEqual(imported.returncode, 0, imported.stderr)
            self.assertIn("منتظر تأییدند", imported.stdout)

    def test_cli_demo_and_search(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            db_path = Path(directory) / "demo.db"
            demo = subprocess.run(
                [sys.executable, "-m", "memory_core", "--db", str(db_path), "demo"],
                cwd=PROJECT_ROOT,
                text=True,
                capture_output=True,
                check=False,
            )
            self.assertEqual(demo.returncode, 0, demo.stderr)
            self.assertIn("خاطرهٔ کم‌خطر خودکار فعال شد", demo.stdout)
            self.assertIn("خاطرهٔ حساس منتظر تأیید ماند", demo.stdout)

            search = subprocess.run(
                [
                    sys.executable,
                    "-m",
                    "memory_core",
                    "--db",
                    str(db_path),
                    "search",
                    "مهدی نمونه",
                ],
                cwd=PROJECT_ROOT,
                text=True,
                capture_output=True,
                check=False,
            )
            self.assertEqual(search.returncode, 0, search.stderr)
            self.assertIn("مِهدی نمونه", search.stdout)


if __name__ == "__main__":
    unittest.main()
