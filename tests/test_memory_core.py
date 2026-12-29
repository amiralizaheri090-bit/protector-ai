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
    MemoryInput,
    PrivateModeError,
    SecretValueError,
    normalize_text,
)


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
        self.assertNotIn("do-not-store-this-value", json.dumps(self.core.export_data()))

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
        exported = self.core.export_data()

        with tempfile.TemporaryDirectory() as directory:
            export_path = Path(directory) / "memory.json"
            markdown_path = Path(directory) / "memory.md"
            self.core.export_json(export_path)
            self.core.export_markdown(markdown_path)
            self.assertIn("مقدار نمونه یک است", markdown_path.read_text(encoding="utf-8"))

            imported = MemoryCore(":memory:")
            try:
                counts = imported.import_json(export_path)
                self.assertEqual(counts["memories"], exported["counts"]["memories"])
                self.assertEqual(imported.get_memory(first.memory["id"])["status"], "active")
                self.assertEqual(imported.get_memory(second.memory["id"])["status"], "proposed")
                self.assertEqual(len(imported.list_conflicts()), 1)
                self.assertTrue(imported.integrity_check()["ok"])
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
        backup = self.core.export_data()
        self.assertEqual(backup["format_version"], 2)
        self.assertIn("checksum_sha256", backup)

        target = MemoryCore(":memory:")
        try:
            target.add_memory("خاطرهٔ فعلی دستگاه مقصد نمونه است.")
            preview = target.preview_import(backup)
            self.assertFalse(preview["would_overwrite"])
            self.assertEqual(preview["tables"]["memories"]["new"], 2)
            merged = target.merge_import(backup)
            self.assertEqual(merged["inserted"]["memories"], 2)
            self.assertEqual(target.get_memory(kept.memory["id"])["text"], kept.memory["text"])
            again = target.merge_import(backup)
            self.assertEqual(again["inserted"]["memories"], 0)
        finally:
            target.close()

        self.core.hard_delete(removed.memory["id"])
        preview = self.core.preview_import(backup)
        self.assertEqual(preview["blocked_by_tombstone"], [removed.memory["id"]])
        merged = self.core.merge_import(backup)
        self.assertEqual(merged["inserted"]["memories"], 0)
        with self.assertRaises(Exception):
            self.core.get_memory(removed.memory["id"])

        damaged = json.loads(json.dumps(backup))
        damaged["tables"]["memories"][0]["text"] = "متن دست‌کاری‌شده"
        with self.assertRaises(Exception):
            self.core.preview_import(damaged)

    def test_merge_never_overwrites_differing_row(self) -> None:
        original = self.core.add_memory("نسخهٔ فعلی حافظه نمونه است.")
        backup = self.core.export_data()
        backup["tables"]["memories"][0]["text"] = "نسخهٔ متفاوت پشتیبان است."
        backup.pop("checksum_sha256")
        preview = self.core.preview_import(backup)
        self.assertEqual(preview["tables"]["memories"]["differing"], 1)
        self.core.merge_import(backup)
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
