// Protector AI Worker.
//
// Contract:
//   GET  /health -> { ok: true, service: "protector-ai" }   (minimal on purpose)
//   POST /chat   -> Authorization: Bearer <PROTECTOR_API_KEY>
//                   JSON { model?, messages, temperature?, max_tokens? }
//                   200 { choices: [{ message: { role, content } }], model, response }
//
// Security notes:
// - The secret is compared by SHA-256 digest in constant time; the raw secret
//   is never logged, echoed, or stored.
// - Rate limiting uses the existing D1 binding (DB): a fixed-window counter
//   per client IP, keyed by an HMAC of the IP so raw IPs are not stored.
//   It counts every POST /chat attempt (including failed auth) so online
//   guessing of the secret is throttled per source IP. It is NOT a complete
//   defense: an attacker rotating many IPs is only slowed per IP, and users
//   behind one shared NAT share a bucket. A strong random secret is the main
//   defense; a Cloudflare rate-limiting / WAF rule is the recommended outer
//   layer. If D1 is unavailable the endpoint fails closed (503) instead of
//   silently dropping the limit.
// - No CORS headers are emitted and OPTIONS is rejected: the only intended
//   client is the Android app, not a browser.
// - Errors are generic and never include provider or internal details.

export const DEFAULT_MODEL = '@cf/meta/llama-3.3-70b-instruct-fp8-fast';

export const LIMITS = Object.freeze({
  maxBodyBytes: 128 * 1024,
  maxMessages: 64,
  maxMessageChars: 16_000,
  maxTotalMessageChars: 48_000,
  maxOutputTokens: 2048,
  defaultOutputTokens: 1024,
  defaultTemperature: 0.7,
  minTemperature: 0,
  maxTemperature: 2,
  maxTokenChars: 512,
  maxResponseChars: 32_000,
  rateLimitPerMinute: 30,
  rateLimitPerDay: 500,
});

const ALLOWED_ROLES = new Set(['system', 'user', 'assistant']);
const ALLOWED_FIELDS = new Set(['model', 'messages', 'temperature', 'max_tokens']);
const ALLOWED_MESSAGE_FIELDS = new Set(['role', 'content']);
// Headers that would put a credential somewhere other than Authorization.
const CREDENTIAL_HEADERS = ['x-api-key', 'api-key', 'x-auth-token'];

const CREATE_TABLE_SQL =
  'CREATE TABLE IF NOT EXISTS protector_rate_limits (' +
  'bucket_key TEXT PRIMARY KEY, count INTEGER NOT NULL, expires_at INTEGER NOT NULL)';
const CREATE_INDEX_SQL =
  'CREATE INDEX IF NOT EXISTS idx_protector_rate_limits_expires ' +
  'ON protector_rate_limits (expires_at)';
const DELETE_EXPIRED_SQL =
  'DELETE FROM protector_rate_limits WHERE expires_at <= ?';
const INCREMENT_SQL =
  'INSERT INTO protector_rate_limits (bucket_key, count, expires_at) VALUES (?, 1, ?) ' +
  'ON CONFLICT(bucket_key) DO UPDATE SET count = protector_rate_limits.count + 1 ' +
  'RETURNING count';

// One table-creation attempt per D1 binding instance (per isolate in
// production, per fake in tests). Failures are not cached, so a later
// request can retry.
const tableReadyByDb = new WeakMap();

function jsonResponse(status, payload, extraHeaders = {}) {
  return new Response(JSON.stringify(payload), {
    status,
    headers: {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store',
      'X-Content-Type-Options': 'nosniff',
      'Referrer-Policy': 'no-referrer',
      'Content-Security-Policy': "default-src 'none'; frame-ancestors 'none'",
      ...extraHeaders,
    },
  });
}

function errorResponse(status, code, message, extraHeaders = {}) {
  return jsonResponse(status, { error: { code, message } }, extraHeaders);
}

const invalidRequest = () =>
  errorResponse(400, 'invalid_request', 'درخواست معتبر نیست.');
const unauthorized = () =>
  errorResponse(401, 'unauthorized', 'احراز هویت معتبر نیست.', {
    'WWW-Authenticate': 'Bearer',
  });
const serviceUnavailable = () =>
  errorResponse(503, 'service_unavailable', 'سرویس فعلاً در دسترس نیست.');

async function sha256(text) {
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text));
  return new Uint8Array(digest);
}

/**
 * Constant-time secret comparison. Both values are hashed first, so the
 * comparison always runs over equal-length digests and does not leak the
 * secret length or a matching prefix. Uses the Workers runtime
 * timingSafeEqual when available, otherwise a full-length XOR accumulate.
 */
export async function secretsEqual(provided, expected) {
  if (typeof provided !== 'string' || typeof expected !== 'string') return false;
  const [providedDigest, expectedDigest] = await Promise.all([
    sha256(provided),
    sha256(expected),
  ]);
  let equal;
  if (typeof crypto.subtle.timingSafeEqual === 'function') {
    equal = crypto.subtle.timingSafeEqual(providedDigest, expectedDigest);
  } else {
    let diff = 0;
    for (let i = 0; i < providedDigest.length; i += 1) {
      diff |= providedDigest[i] ^ expectedDigest[i];
    }
    equal = diff === 0;
  }
  // An empty secret must never authenticate, even against an empty token.
  return equal && provided.length > 0 && expected.length > 0;
}

function parseBearerToken(header) {
  if (typeof header !== 'string') return null;
  const match = /^Bearer[ \t]+([^\s]+)$/i.exec(header.trim());
  if (!match) return null;
  if (match[1].length > LIMITS.maxTokenChars) return null;
  return match[1];
}

function isValidContentType(header) {
  if (typeof header !== 'string') return false;
  const parts = header.split(';').map((part) => part.trim());
  if (parts[0].toLowerCase() !== 'application/json') return false;
  for (const param of parts.slice(1)) {
    const eq = param.indexOf('=');
    if (eq === -1) return false;
    const name = param.slice(0, eq).trim().toLowerCase();
    const value = param.slice(eq + 1).trim().replace(/^"|"$/g, '').toLowerCase();
    // Only a UTF-8 charset parameter is accepted; anything else is rejected
    // rather than silently reinterpreted.
    if (name !== 'charset' || value !== 'utf-8') return false;
  }
  return true;
}

async function readBodyLimited(request, maxBytes) {
  if (!request.body) return { ok: false, reason: 'empty' };
  const reader = request.body.getReader();
  const chunks = [];
  let total = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > maxBytes) {
        await reader.cancel().catch(() => {});
        return { ok: false, reason: 'too_large' };
      }
      chunks.push(value);
    }
  } catch {
    return { ok: false, reason: 'unreadable' };
  }
  if (total === 0) return { ok: false, reason: 'empty' };
  const merged = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    merged.set(chunk, offset);
    offset += chunk.byteLength;
  }
  try {
    return { ok: true, text: new TextDecoder('utf-8', { fatal: true }).decode(merged) };
  } catch {
    return { ok: false, reason: 'invalid_utf8' };
  }
}

function isPlainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function hasForbiddenControlChars(text) {
  // Allow tab / LF / CR; reject other C0 controls and DEL.
  return /[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/.test(text);
}

function validateChatPayload(payload) {
  if (!isPlainObject(payload)) return null;
  for (const key of Object.keys(payload)) {
    if (!ALLOWED_FIELDS.has(key)) return null;
  }

  // Allowlist: only the default model may be requested.
  if (payload.model !== undefined && payload.model !== DEFAULT_MODEL) return null;

  let temperature = LIMITS.defaultTemperature;
  if (payload.temperature !== undefined) {
    if (
      typeof payload.temperature !== 'number' ||
      !Number.isFinite(payload.temperature) ||
      payload.temperature < LIMITS.minTemperature ||
      payload.temperature > LIMITS.maxTemperature
    ) {
      return null;
    }
    temperature = payload.temperature;
  }

  let maxTokens = LIMITS.defaultOutputTokens;
  if (payload.max_tokens !== undefined) {
    if (
      !Number.isInteger(payload.max_tokens) ||
      payload.max_tokens < 1 ||
      payload.max_tokens > LIMITS.maxOutputTokens
    ) {
      return null;
    }
    maxTokens = payload.max_tokens;
  }

  const { messages } = payload;
  if (!Array.isArray(messages) || messages.length < 1 || messages.length > LIMITS.maxMessages) {
    return null;
  }
  let totalChars = 0;
  let hasUserMessage = false;
  const cleanMessages = [];
  for (const message of messages) {
    if (!isPlainObject(message)) return null;
    for (const key of Object.keys(message)) {
      if (!ALLOWED_MESSAGE_FIELDS.has(key)) return null;
    }
    if (!ALLOWED_ROLES.has(message.role)) return null;
    if (
      typeof message.content !== 'string' ||
      message.content.length < 1 ||
      message.content.length > LIMITS.maxMessageChars ||
      hasForbiddenControlChars(message.content)
    ) {
      return null;
    }
    totalChars += message.content.length;
    if (totalChars > LIMITS.maxTotalMessageChars) return null;
    if (message.role === 'user') hasUserMessage = true;
    cleanMessages.push({ role: message.role, content: message.content });
  }
  if (!hasUserMessage) return null;

  return { messages: cleanMessages, temperature, maxTokens };
}

function ensureRateLimitTable(db) {
  let ready = tableReadyByDb.get(db);
  if (!ready) {
    ready = (async () => {
      await db.prepare(CREATE_TABLE_SQL).run();
      await db.prepare(CREATE_INDEX_SQL).run();
    })();
    tableReadyByDb.set(db, ready);
    ready.catch(() => {
      if (tableReadyByDb.get(db) === ready) tableReadyByDb.delete(db);
    });
  }
  return ready;
}

async function identityHash(secret, ip) {
  const key = await crypto.subtle.importKey(
    'raw',
    new TextEncoder().encode(secret),
    { name: 'HMAC', hash: 'SHA-256' },
    false,
    ['sign'],
  );
  const signature = await crypto.subtle.sign(
    'HMAC',
    key,
    new TextEncoder().encode(`protector-rate-limit:${ip}`),
  );
  return [...new Uint8Array(signature).slice(0, 16)]
    .map((byte) => byte.toString(16).padStart(2, '0'))
    .join('');
}

function clientIp(request) {
  // Only Cloudflare's own header is trusted. X-Forwarded-For is spoofable
  // and deliberately ignored. Without the header (local dev) all callers
  // share one conservative bucket.
  const ip = request.headers.get('cf-connecting-ip');
  if (typeof ip === 'string' && /^[0-9a-fA-F:.]{1,45}$/.test(ip)) return ip;
  return 'unknown';
}

/**
 * Fixed-window D1 rate limit. Throws on any store failure so the caller can
 * fail closed. Returns { allowed, retryAfterSeconds }.
 */
async function checkRateLimit(db, secret, ip, nowMs, limits) {
  await ensureRateLimitTable(db);
  await db.prepare(DELETE_EXPIRED_SQL).bind(nowMs).run();

  const identity = await identityHash(secret, ip);
  const windows = [
    { kind: 'm', sizeMs: 60_000, limit: limits.perMinute },
    { kind: 'd', sizeMs: 86_400_000, limit: limits.perDay },
  ];

  let allowed = true;
  let retryAfterSeconds = 0;
  for (const window of windows) {
    const windowStart = Math.floor(nowMs / window.sizeMs);
    const expiresAt = (windowStart + 1) * window.sizeMs;
    const bucketKey = `${window.kind}:${identity}:${windowStart}`;
    const row = await db.prepare(INCREMENT_SQL).bind(bucketKey, expiresAt).first();
    if (!row || typeof row.count !== 'number') {
      throw new Error('rate limit store returned no count');
    }
    if (row.count > window.limit) {
      allowed = false;
      retryAfterSeconds = Math.max(
        retryAfterSeconds,
        Math.max(1, Math.ceil((expiresAt - nowMs) / 1000)),
      );
    }
  }
  return { allowed, retryAfterSeconds };
}

function extractAiText(result) {
  let text = null;
  if (typeof result === 'string') {
    text = result;
  } else if (isPlainObject(result)) {
    if (typeof result.response === 'string') {
      text = result.response;
    } else if (Array.isArray(result.choices) && isPlainObject(result.choices[0])) {
      const choice = result.choices[0];
      if (isPlainObject(choice.message) && typeof choice.message.content === 'string') {
        text = choice.message.content;
      } else if (typeof choice.text === 'string') {
        text = choice.text;
      }
    }
  }
  if (typeof text !== 'string') return null;
  const trimmed = text.trim();
  if (trimmed.length === 0) return null;
  return trimmed.slice(0, LIMITS.maxResponseChars);
}

/**
 * options.now and options.rateLimits exist for unit tests; production uses
 * the defaults via the default export below.
 */
export async function handleRequest(request, env = {}, options = {}) {
  const nowMs = typeof options.now === 'function' ? options.now() : Date.now();
  const rateLimits = {
    perMinute: options.rateLimits?.perMinute ?? LIMITS.rateLimitPerMinute,
    perDay: options.rateLimits?.perDay ?? LIMITS.rateLimitPerDay,
  };

  let url;
  try {
    url = new URL(request.url);
  } catch {
    return invalidRequest();
  }

  if (url.pathname !== '/health' && url.pathname !== '/chat') {
    return errorResponse(404, 'not_found', 'مسیر پیدا نشد.');
  }

  // Credentials must never travel in the URL (they end up in logs), and this
  // API takes no query parameters at all.
  if (url.search !== '' || url.username !== '' || url.password !== '') {
    return invalidRequest();
  }
  for (const header of CREDENTIAL_HEADERS) {
    if (request.headers.has(header)) return invalidRequest();
  }

  if (url.pathname === '/health') {
    if (request.method !== 'GET') {
      return errorResponse(405, 'method_not_allowed', 'روش درخواست مجاز نیست.', {
        Allow: 'GET',
      });
    }
    // Liveness only. Deliberately no model, binding, or configured-state
    // disclosure, and it does not prove /chat is configured.
    return jsonResponse(200, { ok: true, service: 'protector-ai' });
  }

  // POST /chat from here on. OPTIONS and every other method are rejected;
  // no CORS headers are ever emitted.
  if (request.method !== 'POST') {
    return errorResponse(405, 'method_not_allowed', 'روش درخواست مجاز نیست.', {
      Allow: 'POST',
    });
  }

  if (!isValidContentType(request.headers.get('content-type'))) {
    return errorResponse(
      415,
      'unsupported_media_type',
      'نوع محتوای درخواست پشتیبانی نمی‌شود.',
    );
  }

  const contentLength = request.headers.get('content-length');
  if (contentLength !== null) {
    if (!/^\d+$/.test(contentLength.trim())) return invalidRequest();
    if (Number(contentLength) > LIMITS.maxBodyBytes) {
      return errorResponse(413, 'payload_too_large', 'بدنهٔ درخواست بیش از حد بزرگ است.');
    }
  }

  const secret = env.PROTECTOR_API_KEY;
  if (
    typeof secret !== 'string' ||
    secret.length === 0 ||
    !env.DB ||
    typeof env.DB.prepare !== 'function' ||
    !env.AI ||
    typeof env.AI.run !== 'function'
  ) {
    return serviceUnavailable();
  }

  // Count the attempt before auth so secret guessing is throttled too.
  let rateLimit;
  try {
    rateLimit = await checkRateLimit(env.DB, secret, clientIp(request), nowMs, rateLimits);
  } catch {
    return serviceUnavailable();
  }
  if (!rateLimit.allowed) {
    return errorResponse(
      429,
      'rate_limited',
      'درخواست‌ها بیش از حد مجاز است؛ کمی بعد دوباره تلاش کن.',
      { 'Retry-After': String(rateLimit.retryAfterSeconds) },
    );
  }

  const token = parseBearerToken(request.headers.get('authorization'));
  const authorized = await secretsEqual(token ?? '', secret);
  if (!token || !authorized) return unauthorized();

  const body = await readBodyLimited(request, LIMITS.maxBodyBytes);
  if (!body.ok) {
    if (body.reason === 'too_large') {
      return errorResponse(413, 'payload_too_large', 'بدنهٔ درخواست بیش از حد بزرگ است.');
    }
    return invalidRequest();
  }

  let payload;
  try {
    payload = JSON.parse(body.text);
  } catch {
    return invalidRequest();
  }

  const validated = validateChatPayload(payload);
  if (!validated) return invalidRequest();

  let result;
  try {
    result = await env.AI.run(DEFAULT_MODEL, {
      messages: validated.messages,
      temperature: validated.temperature,
      max_tokens: validated.maxTokens,
    });
  } catch {
    // Provider details (quota text, account hints, stack) stay server-side.
    return errorResponse(502, 'bad_gateway', 'سرویس مدل پاسخ معتبر نداد.');
  }

  const content = extractAiText(result);
  if (content === null) {
    return errorResponse(502, 'bad_gateway', 'سرویس مدل پاسخ معتبر نداد.');
  }

  return jsonResponse(200, {
    choices: [{ message: { role: 'assistant', content } }],
    model: DEFAULT_MODEL,
    response: content,
  });
}

export default {
  fetch(request, env) {
    return handleRequest(request, env);
  },
};
