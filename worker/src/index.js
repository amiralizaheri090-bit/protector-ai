// Protector AI Worker.
//
// Contract:
//   GET  /health -> { ok: true, service: "protector-ai" }   (minimal on purpose)
//   POST /chat   -> Authorization: Bearer <PROTECTOR_API_KEY>
//                   JSON { model?, messages, temperature?, max_tokens? }
//                   200 { choices: [{ message: { role, content } }], model, response }
//   POST /tts    -> Authorization: Bearer <PROTECTOR_API_KEY>
//                   JSON { text, voice, ratePercent?, pitchPercent? }
//                   200 audio/mpeg (fa-IR-DilaraNeural or fa-IR-FaridNeural only)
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
  ttsMaxBodyBytes: 16 * 1024,
  ttsMaxTextChars: 1200,
  ttsRateLimitPerMinute: 20,
  ttsRateLimitPerDay: 400,
  ttsMaxAudioBytes: 4 * 1024 * 1024,
});

// The only two voices Protector AI offers, by explicit user choice.
export const TTS_VOICES = Object.freeze({
  'fa-IR-DilaraNeural': 'دل‌آرا',
  'fa-IR-FaridNeural': 'فرید',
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
async function checkRateLimit(db, secret, ip, nowMs, limits, scope = 'chat') {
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
    const bucketKey = `${scope}:${window.kind}:${identity}:${windowStart}`;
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


const TTS_FIELDS = new Set(['text', 'voice', 'ratePercent', 'pitchPercent']);

function validateTtsPayload(payload) {
  if (!isPlainObject(payload)) return null;
  for (const key of Object.keys(payload)) {
    if (!TTS_FIELDS.has(key)) return null;
  }
  if (!Object.prototype.hasOwnProperty.call(TTS_VOICES, payload.voice)) return null;
  if (
    typeof payload.text !== 'string' ||
    payload.text.trim().length < 1 ||
    payload.text.length > LIMITS.ttsMaxTextChars ||
    hasForbiddenControlChars(payload.text)
  ) {
    return null;
  }
  const percent = (value) =>
    value === undefined ||
    (Number.isInteger(value) && value >= 50 && value <= 200);
  if (!percent(payload.ratePercent) || !percent(payload.pitchPercent)) return null;
  return {
    text: payload.text.trim(),
    voice: payload.voice,
    ratePercent: payload.ratePercent ?? 100,
    pitchPercent: payload.pitchPercent ?? 100,
  };
}

function escapeSsml(text) {
  return text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;');
}

export function buildSsml({ text, voice, ratePercent, pitchPercent }) {
  const rate = ratePercent - 100;
  const pitchHz = Math.max(-50, Math.min(50, Math.round((pitchPercent - 100) / 2)));
  const signed = (n, unit) => `${n >= 0 ? '+' : ''}${n}${unit}`;
  return (
    "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
    `<voice name='${voice}'><prosody pitch='${signed(pitchHz, 'Hz')}' ` +
    `rate='${signed(rate, '%')}' volume='+0%'>${escapeSsml(text)}</prosody></voice></speak>`
  );
}

// Microsoft Edge "Read aloud" endpoint. This is NOT the official Azure
// Speech API: Azure needs a paid subscription and a user key, which this
// project deliberately does not embed anywhere. The Edge endpoint is the
// same one the Edge browser uses; it needs no user key, but Microsoft can
// change or block it at any time, so callers must handle failure and the
// app keeps an offline cache plus a transparent system-voice fallback.
// The trusted client token below is the public constant shipped inside
// Edge itself, not a user secret. The endpoint URL is fixed in code; no
// part of it comes from the request, so there is no SSRF surface.
const EDGE_TTS_HOST = 'speech.platform.bing.com';
const EDGE_TRUSTED_CLIENT_TOKEN = '6A5AA1D4EAFF4E9FB37E23D68491D6F4';
const EDGE_CHROMIUM_VERSION = '143.0.3650.75';

// Sec-MS-GEC v2 token for the Edge read-aloud endpoint. Microsoft rotated
// the token format in 2025: the old plain SHA-256 value now gets HTTP 403,
// and the current value is "<cs64>-<sha256>" over a tweaked SHA-256 variant.
// This is a faithful port of the algorithm the Edge client uses (as also
// implemented by the open-source edge-tts project); it is verified against
// known outputs in the worker tests.
const DRM_SHA256_INITIAL = [
  0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
  0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
];
const DRM_SHA256_STATE = [
  0xfd9fbea2, 0x91243ce7, 0xbe499094, 0xcd2e1e0a,
  0x6c006f49, 0x04bd35ab, 0xfeb0a7e4, 0x03effbd2,
];
const DRM_SHA256_SCHEDULE = [
  0xeb24bf9e, 0x1558691f, 0xa0c09ee2, 0x0cfa32ba, 0xa622ee8c, 0xd1dd9491,
  0xc0dd25a0, 0xf9e70ab6, 0xf0c31573, 0x7058ce4e, 0x7188e606, 0x00e5ab33,
  0xd258b060, 0x72766564,
];
const DRM_SHA256_K = [
  0x428a2f98, 0x71374491, 0xb5c0fbcF, 0xe9b5dba5, 0x3956c25b, 0x59f111f1,
  0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3,
  0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786,
  0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147,
  0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
  0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
  0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a,
  0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
  0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];
const DRM_SHA256_ADJUSTMENT = 0xc9dc06a7;
const DRM_SHA256_BLOCK_K = [
  ...DRM_SHA256_K.slice(0, 14), DRM_SHA256_ADJUSTMENT, ...DRM_SHA256_K.slice(15),
];
const DRM_CS64_COEFFICIENTS = [
  [0xe82e91b1, 0xb32700d0], [0x44de24c6, 0x88dff51d], [0x3beb65bc, 0x29514038],
  [0xc89c5933, 0xb328cbdf], [0x8d1ec211, 0xd405b4d5], [0x314ef5d5, 0x26e55f3c],
  [0xe92491b1, 0x607801c6], [0xf0a5b9d5, 0x82b2c1fb], [0x06064cf3, 0xfa51a3da],
  [0xda79fa60, 0x207cc464], [0xbed20560, 0x3c3c74f3], [0x89f9c9f8, 0xd2d14b61],
  [0x35fa38c6, 0xbb04a2c1], [0xcb49e3c6, 0xc5626167],
];
const u32 = (value) => value >>> 0;
const rol16 = (value) => u32((value << 16) | (value >>> 16));
const rotr = (value, bits) => u32((value >>> bits) | (value << (32 - bits)));
const sigma0 = (v) => u32((v >>> 7) ^ (v << 25) ^ (v >>> 18) ^ (v << 14) ^ (v >>> 3));
const sigma1 = (v) => u32((v >>> 17) ^ (v << 15) ^ (v >>> 19) ^ (v << 13) ^ (v >>> 10));

function drmSha256Rounds(state, words, firstRound) {
  let [a, b, c, d, e, f, g, h] = state;
  const constants = firstRound === 14 ? DRM_SHA256_BLOCK_K : DRM_SHA256_K;
  for (let i = firstRound; i < 64; i += 1) {
    const t1 = u32(
      h + (rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)) + (g ^ (e & (f ^ g))) +
        constants[i] + words[i],
    );
    const t2 = u32(
      (rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)) + ((a & b) | (c & (a | b))),
    );
    h = g; g = f; f = e; e = u32(d + t1);
    d = c; c = b; b = a; a = u32(t1 + t2);
  }
  return [a, b, c, d, e, f, g, h];
}

function drmExpandSchedule(words, firstWord) {
  for (let i = firstWord; i < 64; i += 1) {
    words[i] = u32(sigma1(words[i - 2]) + words[i - 7] + sigma0(words[i - 15]) + words[i - 16]);
  }
}

function drmSha256Init(data) {
  const words = new Array(64).fill(0);
  words[14] = (data[0] << 16) | (data[1] << 8) | data[2];
  words[15] = u32((data[3] << 24) | (data[4] << 16) | (data[5] << 8) | data[6]);
  for (let i = 16; i < 30; i += 1) {
    let value = DRM_SHA256_SCHEDULE[i - 16];
    if (i - 2 >= 14) {
      value += i === 16 ? u32(sigma1(words[i - 2]) ^ 0x000b92c0) : sigma1(words[i - 2]);
    }
    if (i - 7 >= 14) value += words[i - 7];
    if (i - 15 >= 14) {
      value += i === 29 ? u32(sigma0(words[i - 15]) ^ 0x059c0b80) : sigma0(words[i - 15]);
    }
    words[i] = u32(value);
  }
  words[30] = u32(
    sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
      DRM_SHA256_ADJUSTMENT - DRM_SHA256_K[14],
  );
  drmExpandSchedule(words, 31);
  const working = drmSha256Rounds(DRM_SHA256_STATE, words, 14);
  return DRM_SHA256_INITIAL.map((x, i) => u32(x + working[i]));
}

function drmSha256Digest(data) {
  const length = 57 + data.length;
  const tail = data.subarray(7);
  const zeroCount = ((55 - length) % 64 + 64) % 64;
  const padded = new Uint8Array(tail.length + 1 + zeroCount + 8);
  padded.set(tail, 0);
  padded[tail.length] = 0x80;
  const view = new DataView(padded.buffer);
  view.setBigUint64(padded.length - 8, BigInt(length * 8));
  let state = drmSha256Init(data.subarray(0, 7));
  for (let offset = 0; offset < padded.length; offset += 64) {
    const words = new Array(64).fill(0);
    for (let i = 0; i < 16; i += 1) {
      words[i] = view.getUint32(offset + i * 4);
    }
    drmExpandSchedule(words, 16);
    const working = drmSha256Rounds(state, words, 0);
    state = state.map((x, i) => u32(x + working[i]));
  }
  const digest = new Uint8Array(32);
  const out = new DataView(digest.buffer);
  state.forEach((word, i) => out.setUint32(i * 4, word));
  return digest;
}

function drmCs64Digest(data, digest) {
  const view = new DataView(digest.buffer, digest.byteOffset, digest.byteLength);
  const keyA = u32(view.getUint32(0, true) | 1);
  const keyB = u32(view.getUint32(4, true) | 1);
  const factors = [Math.imul(keyA, 0x82893933) >>> 0, Math.imul(keyB, 0x82893933) >>> 0];
  const terms = DRM_CS64_COEFFICIENTS.map(
    ([coefficient], i) => Math.imul(coefficient, factors[i % 2]) >>> 0,
  );
  const offsets = DRM_CS64_COEFFICIENTS.map(([, offset]) => offset);
  const wordsData = new Uint8Array(1 + data.length + ((-(1 + data.length)) % 4 + 4) % 4);
  wordsData.set(data, 1);
  const words = [];
  const wv = new DataView(wordsData.buffer);
  for (let i = 0; i + 4 <= wordsData.length; i += 4) words.push(wv.getUint32(i, true));
  if (words.length % 2) words.push(0);
  words.forEach((word, index) => {
    let term = Math.imul(word, index % 2 === 0 ? keyA : keyB) >>> 0;
    let offset = Math.imul(rol16(word), index % 2 === 0 ? 0xef0569fb : 0xc31713db) >>> 0;
    if (index === 0) {
      term = u32(term + Math.imul(0xf2f90b1a, factors[0]));
      offset = u32(offset + 0x0b1a0000);
    }
    terms.push(term);
    offsets.push(offset);
  });
  let swapAcc = 0;
  let swapLast = 0;
  let state = 0;
  let acc = 0;
  for (let index = 0; index < terms.length; index += 2) {
    const x = terms[index];
    const y = terms[index + 1];
    let t = rol16(u32(offsets[index] + x));
    let q = Math.imul(t, 0x76f50f34) >>> 0;
    swapAcc = u32(swapAcc + u32(Math.imul(rol16(q), 0xc3efea97 >>> 0) + q));
    t = rol16(u32(offsets[index + 1] + y));
    q = Math.imul(t, 0x1881ce3c) >>> 0;
    swapLast = u32(Math.imul(rol16(q), 0x35bd1ec9) + q);
    swapAcc = u32(swapAcc + swapLast);
    state = u32(Math.imul(state, keyA) + x);
    state = Math.imul(rol16(state), 0xcf98b111) >>> 0;
    state = Math.imul(rol16(state), 0x87085b9f) >>> 0;
    state = Math.imul(rol16(state), 0x12ceb96d) >>> 0;
    state = Math.imul(rol16(state), 0x257e1d83) >>> 0;
    acc = u32(acc + state);
    t = u32(Math.imul(state, keyB) + y);
    t = Math.imul(rol16(t), 0xa27416f5) >>> 0;
    t = Math.imul(rol16(t), 0xd38396ff) >>> 0;
    state = Math.imul(rol16(Math.imul(rol16(t), 0x7c932b89) >>> 0), 0xbfa49f69) >>> 0;
    acc = u32(acc + state);
  }
  return [u32(swapLast ^ state), u32(swapAcc ^ acc)];
}

export function edgeSecMsGec(nowMs = Date.now()) {
  let ticks = Math.floor(nowMs / 1000) + 11644473600;
  ticks -= ticks % 300;
  const material = new TextEncoder().encode(
    `${BigInt(ticks) * 10000000n}${EDGE_TRUSTED_CLIENT_TOKEN}`,
  );
  const digest = drmSha256Digest(material);
  const [csLow, csHigh] = drmCs64Digest(material, digest);
  const csBytes = new Uint8Array(8);
  const view = new DataView(csBytes.buffer);
  view.setUint32(0, csLow, true);
  view.setUint32(4, csHigh, true);
  const hex = (bytes) =>
    [...bytes].map((byte) => byte.toString(16).padStart(2, '0')).join('').toUpperCase();
  return `${hex(csBytes)}-${hex(digest)}`;
}

function randomHex(bytes) {
  return [...crypto.getRandomValues(new Uint8Array(bytes))]
    .map((byte) => byte.toString(16).padStart(2, '0'))
    .join('')
    .toUpperCase();
}

/**
 * Synthesizes one chunk through the Edge read-aloud WebSocket and returns
 * MP3 bytes. Throws on any protocol, timeout, or size problem; the caller
 * turns that into a generic Persian error without provider details.
 */
export async function synthesizeEdgeTts(validated, nowMs = Date.now()) {
  const gec = await edgeSecMsGec(nowMs);
  const url =
    `https://${EDGE_TTS_HOST}/consumer/speech/synthesize/readaloud/edge/v1` +
    `?TrustedClientToken=${EDGE_TRUSTED_CLIENT_TOKEN}` +
    `&ConnectionId=${randomHex(16).toLowerCase()}` +
    `&Sec-MS-GEC=${gec}&Sec-MS-GEC-Version=2-${EDGE_CHROMIUM_VERSION}`;
  const response = await fetch(url, {
    headers: {
      Upgrade: 'websocket',
      Origin: 'chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold',
      'User-Agent':
        'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 ' +
        '(KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0',
      'Accept-Language': 'en-US,en;q=0.9',
      Cookie: `muid=${randomHex(16)};`,
    },
  });
  const socket = response.webSocket;
  if (!socket) throw new Error(`tts upstream did not upgrade (status ${response.status})`);
  socket.accept();

  const chunks = [];
  const receivedPaths = [];
  let binaryFrames = 0;
  let total = 0;
  try {
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('tts upstream timeout')), 30_000);
      const done = (fn, value) => {
        clearTimeout(timer);
        fn(value);
      };
      let processing = Promise.resolve();
      socket.addEventListener('message', (event) => {
        processing = processing.then(async () => {
        if (typeof event.data === 'string') {
          const pathMatch = /Path:([\w.]+)/.exec(event.data);
          if (pathMatch) receivedPaths.push(pathMatch[1]);
          if (event.data.includes('Path:turn.end')) done(resolve);
          return;
        }
        binaryFrames += 1;
        const buffer =
          event.data instanceof ArrayBuffer
            ? event.data
            : await event.data.arrayBuffer();
        const frame = new Uint8Array(buffer);
        if (frame.length < 2) return;
        const headerLength = (frame[0] << 8) | frame[1];
        const header = new TextDecoder().decode(frame.subarray(2, 2 + headerLength));
        if (!header.includes('Path:audio')) return;
        const audio = frame.subarray(2 + headerLength);
        total += audio.length;
        if (total > LIMITS.ttsMaxAudioBytes) {
          done(reject, new Error('tts audio too large'));
          return;
        }
        chunks.push(audio.slice());
        }).catch(() => {});
      });
      socket.addEventListener('error', () => done(reject, new Error('tts upstream error')));
      socket.addEventListener('close', () => {
        processing.then(() => {
          if (chunks.length === 0) {
            done(reject, new Error('tts upstream closed early'));
          } else {
            done(resolve);
          }
        });
      });

      // Edge expects the JavaScript Date#toString shape, not RFC 7231.
      const timestamp = new Date(nowMs).toUTCString().replace(
        /^(\w{3}), (\d{2}) (\w{3}) (\d{4}) ([\d:]{8}) GMT$/,
        '$1 $3 $2 $4 $5 GMT+0000 (Coordinated Universal Time)',
      );
      socket.send(
        `X-Timestamp:${timestamp}\r\nContent-Type:application/json; charset=utf-8\r\n` +
          'Path:speech.config\r\n\r\n' +
          '{"context":{"synthesis":{"audio":{"metadataoptions":' +
          '{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},' +
          '"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}\r\n',
      );
      socket.send(
        `X-RequestId:${randomHex(16).toLowerCase()}\r\n` +
          'Content-Type:application/ssml+xml\r\n' +
          `X-Timestamp:${timestamp}Z\r\nPath:ssml\r\n\r\n${buildSsml(validated)}`,
      );
    });
  } finally {
    try {
      socket.close();
    } catch {
      // Already closed by the upstream; nothing to clean up.
    }
  }
  if (total === 0) throw new Error(`tts upstream sent no audio (paths: ${receivedPaths.join(',')}) (binary frames: ${binaryFrames})`);
  const audio = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    audio.set(chunk, offset);
    offset += chunk.length;
  }
  return audio;
}

/**
 * options.now, options.rateLimits and options.ttsSynthesize exist for
 * unit tests; production uses
 * the defaults via the default export below.
 */
export async function handleRequest(request, env = {}, options = {}) {
  const nowMs = typeof options.now === 'function' ? options.now() : Date.now();
  const rateLimits = {
    perMinute: options.rateLimits?.perMinute ?? LIMITS.rateLimitPerMinute,
    perDay: options.rateLimits?.perDay ?? LIMITS.rateLimitPerDay,
  };
  const ttsRateLimits = {
    perMinute: options.rateLimits?.ttsPerMinute ?? LIMITS.ttsRateLimitPerMinute,
    perDay: options.rateLimits?.ttsPerDay ?? LIMITS.ttsRateLimitPerDay,
  };

  let url;
  try {
    url = new URL(request.url);
  } catch {
    return invalidRequest();
  }

  if (url.pathname !== '/health' && url.pathname !== '/chat' && url.pathname !== '/tts') {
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

  // POST /chat and POST /tts from here on. OPTIONS and every other
  // method are rejected;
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

  const isTts = url.pathname === '/tts';
  const maxBodyBytes = isTts ? LIMITS.ttsMaxBodyBytes : LIMITS.maxBodyBytes;
  const contentLength = request.headers.get('content-length');
  if (contentLength !== null) {
    if (!/^\d+$/.test(contentLength.trim())) return invalidRequest();
    if (Number(contentLength) > maxBodyBytes) {
      return errorResponse(413, 'payload_too_large', 'بدنهٔ درخواست بیش از حد بزرگ است.');
    }
  }

  const secret = env.PROTECTOR_API_KEY;
  if (
    typeof secret !== 'string' ||
    secret.length === 0 ||
    !env.DB ||
    typeof env.DB.prepare !== 'function' ||
    (!isTts && (!env.AI || typeof env.AI.run !== 'function'))
  ) {
    return serviceUnavailable();
  }

  // Count the attempt before auth so secret guessing is throttled too.
  let rateLimit;
  try {
    rateLimit = await checkRateLimit(
      env.DB,
      secret,
      clientIp(request),
      nowMs,
      isTts ? ttsRateLimits : rateLimits,
      isTts ? 'tts' : 'chat',
    );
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

  const body = await readBodyLimited(request, maxBodyBytes);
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

  if (isTts) {
    const validatedTts = validateTtsPayload(payload);
    if (!validatedTts) return invalidRequest();
    const synthesize = options.ttsSynthesize ?? synthesizeEdgeTts;
    let audio;
    try {
      audio = await synthesize(validatedTts, nowMs);
    } catch {
      // Upstream details stay server-side; the app shows this Persian
      // message and falls back transparently.
      return errorResponse(502, 'bad_gateway', 'سرویس صدای دل‌آرا و فرید پاسخ معتبر نداد.');
    }
    if (!(audio instanceof Uint8Array) || audio.length === 0) {
      return errorResponse(502, 'bad_gateway', 'سرویس صدای دل‌آرا و فرید پاسخ معتبر نداد.');
    }
    return new Response(audio, {
      status: 200,
      headers: {
        'Content-Type': 'audio/mpeg',
        'Content-Length': String(audio.length),
        'Cache-Control': 'no-store',
        'X-Content-Type-Options': 'nosniff',
        'X-Protector-Voice': validatedTts.voice,
      },
    });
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
