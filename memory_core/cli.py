"""Small Persian command-line interface for the local memory prototype."""

from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path

from .core import MemoryCore, MemoryCoreError, MemoryInput


def _print_memory(memory: dict) -> None:
    print(f"شناسه: {memory['id']}")
    print(f"متن: {memory['text']}")
    print(
        "وضعیت: {status}؛ نوع: {memory_type}؛ دامنه: {scope}؛ حساسیت: {sensitivity}".format(
            **memory
        )
    )
    if memory.get("open_conflict_ids"):
        print("تعارض باز دارد و نباید بی‌صدا یکی از نسخه‌ها انتخاب شود.")


def _demo(core: MemoryCore) -> None:
    tea = core.add_memory(
        "کاربر چای کم‌رنگ را ترجیح می‌دهد.",
        memory_type="preference",
        scope="global",
        source_kind="direct_user",
        sensitivity="normal",
        confidence=1.0,
    )
    health = core.add_memory(
        "یک اطلاعات سلامتی نمونه برای آزمون صندوق بررسی ثبت شده است.",
        memory_type="health_note",
        scope="health",
        source_kind="direct_user",
        sensitivity="health",
        confidence=1.0,
    )
    entity = core.add_entity(
        "مِهدی نمونه",
        "person",
        pronunciation="مِهدی نمونه",
        description="موجودیت ساختگی برای آزمون حفظ اعراب و جست‌وجو",
        aliases=["مهدی نمونه"],
    )
    named = core.add_memory(
        "نام دقیق مِهدی نمونه با اعراب حفظ می‌شود.",
        memory_type="fact",
        scope="global",
        source_kind="direct_user",
        sensitivity="normal",
        confidence=1.0,
        entity_ids=[entity["id"]],
    )
    print("نمونهٔ محلی ساخته شد.")
    print(f"خاطرهٔ کم‌خطر خودکار فعال شد: {tea.memory['id']}")
    print(f"خاطرهٔ حساس منتظر تأیید ماند: {health.proposal['id'] if health.proposal else ''}")
    print(f"خاطرهٔ نام دقیق فعال شد: {named.memory['id']}")
    print("جست‌وجوی «مهدی نمونه» بدون اعراب:")
    for memory in core.search("مهدی نمونه"):
        _print_memory(memory)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="protector-memory",
        description="نمونهٔ محلی هستهٔ حافظهٔ Protector AI",
    )
    parser.add_argument("--db", default="protector-memory.db", help="مسیر پایگاه دادهٔ SQLite")
    subparsers = parser.add_subparsers(dest="command", required=True)

    subparsers.add_parser("init", help="ساخت یا بررسی پایگاه داده")
    subparsers.add_parser("demo", help="ساخت دادهٔ ساختگی و نمایش قانون ذخیره")
    subparsers.add_parser("stats", help="نمایش شمار رکوردها و بررسی یکپارچگی")
    subparsers.add_parser("proposals", help="نمایش صندوق بررسی حافظه")
    subparsers.add_parser("conflicts", help="نمایش تعارض‌های باز")

    add = subparsers.add_parser("add", help="افزودن خاطره با قانون ذخیره")
    add.add_argument("text", help="متن دقیق خاطره")
    add.add_argument("--type", dest="memory_type", default="fact")
    add.add_argument("--scope", default="global")
    add.add_argument("--source", dest="source_kind", default="direct_user")
    add.add_argument("--sensitivity", default="normal")
    add.add_argument("--confidence", type=float, default=1.0)
    add.add_argument("--fictional", action="store_true")

    search = subparsers.add_parser("search", help="جست‌وجوی خاطره‌های فعال")
    search.add_argument("query")
    search.add_argument("--scope", default=None)
    search.add_argument("--include-old", action="store_true")
    search.add_argument("--include-proposed", action="store_true")

    listing = subparsers.add_parser("list", help="فهرست خاطره‌ها")
    listing.add_argument("--status", default=None)
    listing.add_argument("--scope", default=None)

    approve = subparsers.add_parser("approve", help="تأیید پیشنهاد حافظه")
    approve.add_argument("proposal_id")
    approve.add_argument("--text", default=None, help="متن اصلاح‌شده هنگام تأیید")

    reject = subparsers.add_parser("reject", help="رد پیشنهاد حافظه")
    reject.add_argument("proposal_id")
    reject.add_argument("--reason", default=None)

    defer = subparsers.add_parser("defer", help="موکول کردن پیشنهاد حافظه")
    defer.add_argument("proposal_id")

    delete = subparsers.add_parser("delete", help="حذف قابل بازیابی یا حذف کامل")
    delete.add_argument("memory_id")
    delete.add_argument("--hard", action="store_true")

    restore = subparsers.add_parser("restore", help="بازیابی حذف قابل بازیابی")
    restore.add_argument("memory_id")

    export_json = subparsers.add_parser(
        "export-json", help="خروجی ساخت‌یافتهٔ JSON با امضای کلید صریح"
    )
    export_json.add_argument("path")

    export_md = subparsers.add_parser("export-markdown", help="خروجی انسانی Markdown")
    export_md.add_argument("path")

    import_json = subparsers.add_parser(
        "import-json", help="وارد کردن پشتیبان امضاشده در پایگاه خالی"
    )
    import_json.add_argument("path")

    preview_import = subparsers.add_parser(
        "preview-import", help="پیش‌نمایش تفاوت پشتیبان امضاشده بدون تغییر حافظه"
    )
    preview_import.add_argument("path")

    merge_import = subparsers.add_parser(
        "merge-import", help="ادغام پشتیبان امضاشده بدون بازنویسی حافظهٔ فعلی"
    )
    merge_import.add_argument("path")

    # The signing key itself is read from an environment variable the
    # user sets for this command; it is never stored in the database,
    # the backup file or the command line.
    for subparser in (export_json, import_json, preview_import, merge_import):
        subparser.add_argument(
            "--key-env",
            default="PROTECTOR_MEMORY_EXPORT_KEY",
            help="نام متغیر محیطی کلید امضای پشتیبان",
        )

    explain = subparsers.add_parser("explain", help="توضیح منبع و دلیل ذخیرهٔ یک خاطره")
    explain.add_argument("memory_id")

    private = subparsers.add_parser("private-mode", help="روشن یا خاموش کردن حالت خصوصی بدون ذخیره")
    private.add_argument("state", choices=["on", "off"])

    auto = subparsers.add_parser("auto-learning", help="روشن یا خاموش کردن یادگیری خودکار")
    auto.add_argument("state", choices=["on", "off"])

    return parser


def _signing_key(args: argparse.Namespace) -> str:
    key = os.environ.get(args.key_env, "")
    if not key:
        raise MemoryCoreError(
            f"کلید امضای پشتیبان در متغیر محیطی {args.key_env} نیست؛ "
            "خود کلید در پایگاه یا فایل پشتیبان ذخیره نمی‌شود."
        )
    return key


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        with MemoryCore(args.db) as core:
            if args.command == "init":
                print(f"پایگاه داده آماده است: {Path(args.db).expanduser()}")
                print(json.dumps(core.integrity_check(), ensure_ascii=False, indent=2))
            elif args.command == "demo":
                if core.stats()["memories"]:
                    raise MemoryCoreError("برای demo یک پایگاه دادهٔ خالی انتخاب کن.")
                _demo(core)
            elif args.command == "stats":
                print(json.dumps(core.integrity_check(), ensure_ascii=False, indent=2))
            elif args.command == "add":
                result = core.propose_memory(
                    MemoryInput(
                        text=args.text,
                        memory_type=args.memory_type,
                        scope=args.scope,
                        source_kind=args.source_kind,
                        sensitivity=args.sensitivity,
                        confidence=args.confidence,
                        fictional=args.fictional,
                    )
                )
                if result.duplicate:
                    print("این خاطره از قبل هست و نسخهٔ تکراری ساخته نشد.")
                elif result.auto_activated:
                    print("خاطرهٔ کم‌خطر خودکار فعال شد و در صندوق بررسی دیده می‌شود.")
                else:
                    print("خاطره فعال نشد و منتظر تأیید ماند.")
                    print("دلیل بررسی: " + "، ".join(result.confirmation_reasons))
                _print_memory(result.memory)
                if result.proposal:
                    print(f"شناسهٔ پیشنهاد: {result.proposal['id']}")
            elif args.command == "search":
                results = core.search(
                    args.query,
                    scope=args.scope,
                    include_old=args.include_old,
                    include_proposed=args.include_proposed,
                )
                if not results:
                    print("خاطرهٔ فعالی پیدا نشد.")
                for memory in results:
                    _print_memory(memory)
                    print()
            elif args.command == "list":
                memories = core.list_memories(status=args.status, scope=args.scope)
                if not memories:
                    print("خاطره‌ای نیست.")
                for memory in memories:
                    _print_memory(memory)
                    print()
            elif args.command == "proposals":
                proposals = core.list_review_inbox(include_auto=True)
                if not proposals:
                    print("صندوق بررسی خالی است.")
                for proposal in proposals:
                    print(f"شناسهٔ پیشنهاد: {proposal['id']}")
                    print(f"متن: {proposal['text']}")
                    print(
                        f"وضعیت پیشنهاد: {proposal['status']}؛ دلیل: {proposal['proposal_reason']}"
                    )
                    print()
            elif args.command == "conflicts":
                conflicts = core.list_conflicts(status="open")
                if not conflicts:
                    print("تعارض بازی نیست.")
                for conflict in conflicts:
                    print(f"شناسهٔ تعارض: {conflict['id']}")
                    print(conflict["summary"])
                    for memory in conflict["memories"]:
                        _print_memory(memory)
                    print()
            elif args.command == "approve":
                memory = core.approve_proposal(args.proposal_id, edited_text=args.text)
                print("پیشنهاد تأیید و خاطره فعال شد.")
                _print_memory(memory)
            elif args.command == "reject":
                memory = core.reject_proposal(args.proposal_id, reason=args.reason)
                print("پیشنهاد رد شد و به‌عنوان واقعیت فعال استفاده نمی‌شود.")
                _print_memory(memory)
            elif args.command == "defer":
                proposal = core.defer_proposal(args.proposal_id)
                print(f"تصمیم پیشنهاد به بعد موکول شد: {proposal['id']}")
            elif args.command == "delete":
                if args.hard:
                    core.hard_delete(args.memory_id)
                    print("خاطره به‌طور کامل حذف شد و از شاخص جست‌وجو هم پاک شد.")
                else:
                    memory = core.soft_delete(args.memory_id)
                    print("خاطره حذف قابل بازیابی شد و در جست‌وجوی فعال نمی‌آید.")
                    _print_memory(memory)
            elif args.command == "restore":
                memory = core.restore(args.memory_id)
                print("خاطره بازیابی و دوباره فعال شد.")
                _print_memory(memory)
            elif args.command == "export-json":
                output = core.export_json(args.path, signing_key=_signing_key(args))
                print(f"خروجی JSON امضاشده ساخته شد: {output}")
            elif args.command == "export-markdown":
                output = core.export_markdown(args.path)
                print(f"خروجی Markdown ساخته شد: {output}")
            elif args.command == "import-json":
                counts = core.import_json(args.path, signing_key=_signing_key(args))
                print("وارد کردن تمام شد؛ خاطره‌های واردشده منتظر تأییدند.")
                print(json.dumps(counts, ensure_ascii=False, indent=2))
            elif args.command == "preview-import":
                print(
                    json.dumps(
                        core.preview_import_json(args.path, signing_key=_signing_key(args)),
                        ensure_ascii=False,
                        indent=2,
                    )
                )
            elif args.command == "merge-import":
                print(
                    json.dumps(
                        core.merge_import_json(args.path, signing_key=_signing_key(args)),
                        ensure_ascii=False,
                        indent=2,
                    )
                )
            elif args.command == "explain":
                print(json.dumps(core.explain_memory(args.memory_id), ensure_ascii=False, indent=2))
            elif args.command == "private-mode":
                enabled = args.state == "on"
                core.set_private_mode(enabled)
                print(
                    "حالت خصوصی روشن شد؛ خاطرهٔ تازه ذخیره نمی‌شود."
                    if enabled
                    else "حالت خصوصی خاموش شد."
                )
            elif args.command == "auto-learning":
                enabled = args.state == "on"
                core.set_auto_learning(enabled)
                print("یادگیری خودکار روشن شد." if enabled else "یادگیری خودکار خاموش شد.")
    except (MemoryCoreError, OSError, ValueError) as exc:
        print(f"خطا: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
