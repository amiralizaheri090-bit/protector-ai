-- جدول rate limit در دیتابیس موجود D1 ‏(binding ‏DB).
-- سورس Worker همین جدول را با IF NOT EXISTS در اولین درخواست هم می‌سازد؛
-- این فایل برای اعمال دستی و شفاف پیش از deploy است، مثلاً:
--   wrangler d1 execute protector-ai-db --remote --file schema.sql
-- bucket_key شامل HMAC آی‌پی است، نه آی‌پی خام.
CREATE TABLE IF NOT EXISTS protector_rate_limits (
  bucket_key TEXT PRIMARY KEY,
  count INTEGER NOT NULL,
  expires_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_protector_rate_limits_expires
  ON protector_rate_limits (expires_at);
