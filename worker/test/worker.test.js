import assert from 'node:assert/strict';
import { test } from 'node:test';

import { DEFAULT_MODEL, LIMITS, handleRequest, secretsEqual } from '../src/index.js';

// Fake value for tests only; never a real secret.
const TEST_SECRET = 'test-secret-not-real';
const TEST_IP = '203.0.113.7';

// In-memory stand-in for the D1 binding, implementing exactly the statement
// shapes src/index.js issues: CREATE (run), DELETE expired (run), and the
// INSERT ... ON CONFLICT ... RETURNING count upsert (first).
class FakeD1 {
  constructor() {
    this.rows = new Map(); // bucket_key -> { count, expires_at }
    this.createStatements = 0;
    this.fail = false;
  }

  prepare(sql) {
    const db = this;
    let bound = [];
    const statement = {
      bind(...values) {
        bound = values;
        return statement;
      },
      async run() {
        if (db.fail) throw new Error('fake d1 failure with internal detail');
        if (sql.startsWith('CREATE')) {
          db.createStatements += 1;
          return { success: true };
        }
        if (sql.startsWith('DELETE')) {
          const [now] = bound;
          for (const [key, row] of db.rows) {
            if (row.expires_at <= now) db.rows.delete(key);
          }
          return { success: true };
        }
        throw new Error(`unexpected SQL in fake: ${sql}`);
      },
      async first() {
        if (db.fail) throw new Error('fake d1 failure with internal detail');
        if (sql.startsWith('INSERT INTO protector_rate_limits')) {
          const [bucketKey, expiresAt] = bound;
          const existing = db.rows.get(bucketKey);
          const count = existing ? existing.count + 1 : 1;
          db.rows.set(bucketKey, { count, expires_at: expiresAt });
          return { count };
        }
        throw new Error(`unexpected SQL in fake: ${sql}`);
      },
    };
    return statement;
  }
}

function makeAi(behavior = {}) {
  const calls = [];
  return {
    calls,
    async run(model, params) {
      calls.push({ model, params });
      if (behavior.throw) throw new Error(behavior.throw);
      return 'result' in behavior ? behavior.result : { response: 'پاسخ آزمایشی' };
    },
  };
}

function makeEnv(overrides = {}) {
  return {
    PROTECTOR_API_KEY: TEST_SECRET,
    DB: new FakeD1(),
    AI: makeAi(),
    ...overrides,
  };
}

function chatRequest(body, { headers = {}, url = 'https://worker.example/chat' } = {}) {
  return new Request(url, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json; charset=utf-8',
      Authorization: `Bearer ${TEST_SECRET}`,
      'CF-Connecting-IP': TEST_IP,
      ...headers,
    },
    body: typeof body === 'string' ? body : JSON.stringify(body),
  });
}

function validBody(overrides = {}) {
  return {
    model: DEFAULT_MODEL,
    messages: [
      { role: 'system', content: 'تو Protector AI هستی.' },
      { role: 'user', content: 'سلام' },
    ],
    temperature: 0.7,
    ...overrides,
  };
}

async function assertGenericError(response, status) {
  assert.equal(response.status, status);
  assert.equal(response.headers.get('access-control-allow-origin'), null);
  const payload = await response.json();
  assert.equal(typeof payload.error.code, 'string');
  assert.equal(typeof payload.error.message, 'string');
  assert.deepEqual(Object.keys(payload), ['error']);
  assert.deepEqual(Object.keys(payload.error).sort(), ['code', 'message']);
  return payload;
}

// ---------- health ----------

test('GET /health is minimal and discloses no model, binding, or configured state', async () => {
  const response = await handleRequest(
    new Request('https://worker.example/health'),
    makeEnv(),
  );
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('access-control-allow-origin'), null);
  assert.equal(response.headers.get('cache-control'), 'no-store');
  assert.equal(response.headers.get('x-content-type-options'), 'nosniff');
  const payload = await response.json();
  assert.deepEqual(payload, { ok: true, service: 'protector-ai' });
});

test('health stays a liveness check even when chat is not configured', async () => {
  const response = await handleRequest(new Request('https://worker.example/health'), {});
  assert.equal(response.status, 200);
  assert.deepEqual(await response.json(), { ok: true, service: 'protector-ai' });
});

test('wrong methods and OPTIONS are rejected without CORS headers', async () => {
  const env = makeEnv();
  for (const [path, method, allow] of [
    ['/health', 'POST', 'GET'],
    ['/health', 'OPTIONS', 'GET'],
    ['/chat', 'GET', 'POST'],
    ['/chat', 'PUT', 'POST'],
    ['/chat', 'DELETE', 'POST'],
    ['/chat', 'OPTIONS', 'POST'],
  ]) {
    const response = await handleRequest(
      new Request(`https://worker.example${path}`, {
        method,
        headers: {
          Origin: 'https://evil.example',
          'Access-Control-Request-Method': 'POST',
        },
      }),
      env,
    );
    await assertGenericError(response, 405);
    assert.equal(response.headers.get('allow'), allow);
    assert.equal(response.headers.get('access-control-allow-methods'), null);
  }
  assert.equal(env.AI.calls.length, 0);
});

test('unknown paths are a generic 404', async () => {
  const env = makeEnv();
  for (const path of ['/', '/chat/', '/admin', '/healthz']) {
    const response = await handleRequest(
      new Request(`https://worker.example${path}`),
      env,
    );
    await assertGenericError(response, 404);
  }
});

test('query strings and credentials in the URL are rejected', async () => {
  const env = makeEnv();
  const health = await handleRequest(
    new Request(`https://worker.example/health?api_key=${TEST_SECRET}`),
    env,
  );
  await assertGenericError(health, 400);

  const chat = await handleRequest(
    chatRequest(validBody(), { url: `https://worker.example/chat?token=${TEST_SECRET}` }),
    env,
  );
  await assertGenericError(chat, 400);

  const anyQuery = await handleRequest(
    chatRequest(validBody(), { url: 'https://worker.example/chat?debug=1' }),
    env,
  );
  await assertGenericError(anyQuery, 400);
  assert.equal(env.AI.calls.length, 0);
});

test('credential headers other than Authorization are rejected', async () => {
  const env = makeEnv();
  for (const header of ['X-Api-Key', 'Api-Key', 'X-Auth-Token']) {
    const response = await handleRequest(
      chatRequest(validBody(), { headers: { [header]: TEST_SECRET } }),
      env,
    );
    await assertGenericError(response, 400);
  }
  assert.equal(env.AI.calls.length, 0);
});

// ---------- happy path ----------

test('POST /chat succeeds with the Android contract and caps output tokens by default', async () => {
  const env = makeEnv();
  const response = await handleRequest(chatRequest(validBody()), env);
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('access-control-allow-origin'), null);
  const payload = await response.json();
  assert.equal(payload.choices[0].message.role, 'assistant');
  assert.equal(payload.choices[0].message.content, 'پاسخ آزمایشی');
  assert.equal(payload.response, 'پاسخ آزمایشی');
  assert.equal(payload.model, DEFAULT_MODEL);

  assert.equal(env.AI.calls.length, 1);
  assert.equal(env.AI.calls[0].model, DEFAULT_MODEL);
  assert.equal(env.AI.calls[0].params.temperature, 0.7);
  assert.equal(env.AI.calls[0].params.max_tokens, LIMITS.defaultOutputTokens);
  assert.deepEqual(env.AI.calls[0].params.messages, validBody().messages);
});

test('model may be omitted; explicit temperature and max_tokens are honored', async () => {
  const env = makeEnv();
  const body = validBody({ temperature: 0, max_tokens: LIMITS.maxOutputTokens });
  delete body.model;
  const response = await handleRequest(chatRequest(body), env);
  assert.equal(response.status, 200);
  assert.equal(env.AI.calls[0].model, DEFAULT_MODEL);
  assert.equal(env.AI.calls[0].params.temperature, 0);
  assert.equal(env.AI.calls[0].params.max_tokens, LIMITS.maxOutputTokens);
});

test('Origin header does not produce CORS headers on success', async () => {
  const env = makeEnv();
  const response = await handleRequest(
    chatRequest(validBody(), { headers: { Origin: 'https://evil.example' } }),
    env,
  );
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('access-control-allow-origin'), null);
});

test('Workers AI choices-shaped results are accepted', async () => {
  const env = makeEnv({
    AI: makeAi({
      result: { choices: [{ message: { role: 'assistant', content: '  جواب  ' } }] },
    }),
  });
  const response = await handleRequest(chatRequest(validBody()), env);
  assert.equal(response.status, 200);
  assert.equal((await response.json()).response, 'جواب');
});

// ---------- auth ----------

test('secretsEqual compares by digest and never accepts empty values', async () => {
  assert.equal(await secretsEqual('abc', 'abc'), true);
  assert.equal(await secretsEqual('abc', 'abd'), false);
  assert.equal(await secretsEqual('abc', 'abcd'), false);
  assert.equal(await secretsEqual('', ''), false);
  assert.equal(await secretsEqual('', 'abc'), false);
  assert.equal(await secretsEqual(null, 'abc'), false);
});

test('missing, malformed, and wrong bearer tokens get a generic 401', async () => {
  const env = makeEnv();
  const attempts = [
    {},
    { Authorization: TEST_SECRET },
    { Authorization: 'Bearer' },
    { Authorization: 'Bearer ' },
    { Authorization: `Basic ${TEST_SECRET}` },
    { Authorization: `Bearer ${TEST_SECRET} extra` },
    { Authorization: 'Bearer wrong-secret' },
    { Authorization: `Bearer ${'x'.repeat(LIMITS.maxTokenChars + 1)}` },
  ];
  for (const headers of attempts) {
    const request = chatRequest(validBody(), { headers });
    if (!('Authorization' in headers)) request.headers.delete('Authorization');
    const response = await handleRequest(request, env);
    const payload = await assertGenericError(response, 401);
    assert.equal(response.headers.get('www-authenticate'), 'Bearer');
    assert.ok(!JSON.stringify(payload).includes(TEST_SECRET));
  }
  assert.equal(env.AI.calls.length, 0);
});

test('bearer scheme is case-insensitive', async () => {
  const env = makeEnv();
  const response = await handleRequest(
    chatRequest(validBody(), { headers: { Authorization: `bearer ${TEST_SECRET}` } }),
    env,
  );
  assert.equal(response.status, 200);
});

// ---------- content type and body ----------

test('wrong or missing content type is 415; json with utf-8 charset is accepted', async () => {
  const env = makeEnv();
  for (const contentType of ['text/plain', 'application/jsonx', 'text/json', 'application/json; charset=latin1']) {
    const response = await handleRequest(
      chatRequest(validBody(), { headers: { 'Content-Type': contentType } }),
      env,
    );
    await assertGenericError(response, 415);
  }

  const noContentType = new Request('https://worker.example/chat', {
    method: 'POST',
    headers: { Authorization: `Bearer ${TEST_SECRET}`, 'CF-Connecting-IP': TEST_IP },
    body: new TextEncoder().encode(JSON.stringify(validBody())),
  });
  noContentType.headers.delete('Content-Type');
  await assertGenericError(await handleRequest(noContentType, env), 415);
  assert.equal(env.AI.calls.length, 0);

  const bare = await handleRequest(
    chatRequest(validBody(), { headers: { 'Content-Type': 'application/json' } }),
    env,
  );
  assert.equal(bare.status, 200);
});

test('invalid JSON, non-object payloads, and unknown fields are 400', async () => {
  const env = makeEnv();
  for (const body of [
    '{not json',
    '[]',
    '"hello"',
    'null',
    JSON.stringify(validBody({ stream: true })),
    JSON.stringify(validBody({ api_key: TEST_SECRET })),
    JSON.stringify({ ...validBody(), ['__proto__']: { polluted: true } }),
  ]) {
    const response = await handleRequest(chatRequest(body), env);
    await assertGenericError(response, 400);
  }
  assert.equal(env.AI.calls.length, 0);
  assert.equal({}.polluted, undefined);
});

test('oversized body is 413 by content-length and by streamed size', async () => {
  const env = makeEnv();
  const huge = JSON.stringify(validBody({ messages: [{ role: 'user', content: 'x'.repeat(LIMITS.maxBodyBytes) }] }));
  await assertGenericError(await handleRequest(chatRequest(huge), env), 413);

  // Chunked stream without a content-length: the streaming cap must catch it.
  const chunk = new TextEncoder().encode('x'.repeat(64 * 1024));
  const stream = new ReadableStream({
    start(controller) {
      controller.enqueue(chunk);
      controller.enqueue(chunk);
      controller.enqueue(chunk);
      controller.close();
    },
  });
  const streamed = new Request('https://worker.example/chat', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${TEST_SECRET}`,
      'CF-Connecting-IP': TEST_IP,
    },
    body: stream,
    duplex: 'half',
  });
  await assertGenericError(await handleRequest(streamed, env), 413);
  assert.equal(env.AI.calls.length, 0);
});

// ---------- payload validation ----------

test('only the default model is allowlisted', async () => {
  const env = makeEnv();
  for (const model of ['@cf/meta/llama-3.1-8b-instruct', 'gpt-4o', '', 42, null]) {
    const response = await handleRequest(chatRequest(validBody({ model })), env);
    await assertGenericError(response, 400);
  }
  assert.equal(env.AI.calls.length, 0);
});

test('temperature and max_tokens are range-checked', async () => {
  const env = makeEnv();
  for (const overrides of [
    { temperature: -0.1 },
    { temperature: LIMITS.maxTemperature + 0.1 },
    { temperature: '0.7' },
    { temperature: null },
    { max_tokens: 0 },
    { max_tokens: LIMITS.maxOutputTokens + 1 },
    { max_tokens: 12.5 },
    { max_tokens: '1024' },
  ]) {
    const response = await handleRequest(chatRequest(validBody(overrides)), env);
    await assertGenericError(response, 400);
  }
  assert.equal(env.AI.calls.length, 0);
});

test('message count, roles, lengths, and shape are capped', async () => {
  const env = makeEnv();
  const cases = [
    { messages: [] },
    { messages: 'سلام' },
    { messages: Array.from({ length: LIMITS.maxMessages + 1 }, () => ({ role: 'user', content: 'سلام' })) },
    { messages: [{ role: 'tool', content: 'سلام' }] },
    { messages: [{ role: 'developer', content: 'سلام' }] },
    { messages: [{ role: 'system', content: 'فقط سیستم' }] },
    { messages: [{ role: 'user', content: '' }] },
    { messages: [{ role: 'user', content: 42 }] },
    { messages: [{ role: 'user', content: [{ type: 'text', text: 'سلام' }] }] },
    { messages: [{ role: 'user', content: 'x'.repeat(LIMITS.maxMessageChars + 1) }] },
    {
      messages: Array.from({ length: 4 }, () => ({
        role: 'user',
        content: 'x'.repeat(LIMITS.maxMessageChars),
      })),
    },
    { messages: [{ role: 'user', content: 'سلام', name: 'extra' }] },
    { messages: [{ role: 'user', content: 'bad\u0000char' }] },
    { messages: [null] },
  ];
  for (const overrides of cases) {
    const response = await handleRequest(chatRequest(validBody(overrides)), env);
    await assertGenericError(response, 400);
  }
  assert.equal(env.AI.calls.length, 0);
});

// ---------- rate limiting ----------

test('per-minute rate limit returns 429 with Retry-After and stops calling AI', async () => {
  const env = makeEnv();
  const options = { rateLimits: { perMinute: 2, perDay: 100 }, now: () => 1_700_000_000_000 };
  assert.equal((await handleRequest(chatRequest(validBody()), env, options)).status, 200);
  assert.equal((await handleRequest(chatRequest(validBody()), env, options)).status, 200);
  const limited = await handleRequest(chatRequest(validBody()), env, options);
  await assertGenericError(limited, 429);
  assert.ok(Number(limited.headers.get('retry-after')) >= 1);
  assert.equal(env.AI.calls.length, 2);
});

test('failed auth attempts count toward the rate limit (secret guessing is throttled)', async () => {
  const env = makeEnv();
  const options = { rateLimits: { perMinute: 2, perDay: 100 }, now: () => 1_700_000_000_000 };
  for (let i = 0; i < 2; i += 1) {
    const response = await handleRequest(
      chatRequest(validBody(), { headers: { Authorization: 'Bearer guess' } }),
      env,
      options,
    );
    await assertGenericError(response, 401);
  }
  const third = await handleRequest(chatRequest(validBody()), env, options);
  await assertGenericError(third, 429);
  assert.equal(env.AI.calls.length, 0);
});

test('per-day rate limit applies independently and windows reset', async () => {
  const env = makeEnv();
  let now = 1_700_000_000_000;
  const options = { rateLimits: { perMinute: 100, perDay: 1 }, now: () => now };
  assert.equal((await handleRequest(chatRequest(validBody()), env, options)).status, 200);
  await assertGenericError(await handleRequest(chatRequest(validBody()), env, options), 429);
  now += 86_400_000; // next UTC day window
  assert.equal((await handleRequest(chatRequest(validBody()), env, options)).status, 200);
});

test('rate limit buckets store an HMAC of the IP, never the raw IP', async () => {
  const env = makeEnv();
  await handleRequest(chatRequest(validBody()), env);
  const keys = [...env.DB.rows.keys()];
  assert.equal(keys.length, 2); // minute + day buckets
  for (const key of keys) {
    assert.ok(!key.includes(TEST_IP), `bucket key leaked raw IP: ${key}`);
    assert.match(key, /^(chat|tts):[md]:[0-9a-f]{32}:\d+$/);
  }
});

test('different IPs have separate buckets; spoofed X-Forwarded-For is ignored', async () => {
  const env = makeEnv();
  const options = { rateLimits: { perMinute: 1, perDay: 100 }, now: () => 1_700_000_000_000 };
  assert.equal((await handleRequest(chatRequest(validBody()), env, options)).status, 200);
  // Same real IP, forged forwarding header: still limited.
  const spoofed = await handleRequest(
    chatRequest(validBody(), { headers: { 'X-Forwarded-For': '198.51.100.9' } }),
    env,
    options,
  );
  await assertGenericError(spoofed, 429);
  // A genuinely different connecting IP gets its own bucket.
  const other = await handleRequest(
    chatRequest(validBody(), { headers: { 'CF-Connecting-IP': '198.51.100.9' } }),
    env,
    options,
  );
  assert.equal(other.status, 200);
});

test('rate limit table is created once per DB binding', async () => {
  const env = makeEnv();
  await handleRequest(chatRequest(validBody()), env);
  await handleRequest(chatRequest(validBody()), env);
  assert.equal(env.DB.createStatements, 2); // table + index, first request only
});

// ---------- fail-closed configuration and provider errors ----------

test('missing secret, DB, or AI binding fails closed with a generic 503', async () => {
  for (const env of [
    makeEnv({ PROTECTOR_API_KEY: undefined }),
    makeEnv({ PROTECTOR_API_KEY: '' }),
    makeEnv({ DB: undefined }),
    makeEnv({ AI: undefined }),
    {},
  ]) {
    const response = await handleRequest(chatRequest(validBody()), env);
    const payload = await assertGenericError(response, 503);
    assert.ok(!JSON.stringify(payload).includes('chatConfigured'));
  }
});

test('D1 failure fails closed instead of dropping the rate limit', async () => {
  const env = makeEnv();
  env.DB.fail = true;
  const response = await handleRequest(chatRequest(validBody()), env);
  const payload = await assertGenericError(response, 503);
  assert.ok(!JSON.stringify(payload).includes('internal detail'));
  assert.equal(env.AI.calls.length, 0);
});

test('AI provider errors and empty answers are a generic 502 without details', async () => {
  const throwing = makeEnv({
    AI: makeAi({ throw: 'quota exceeded for account secret-account-id neuron detail' }),
  });
  const response = await handleRequest(chatRequest(validBody()), throwing);
  const payload = await assertGenericError(response, 502);
  assert.ok(!JSON.stringify(payload).includes('secret-account-id'));
  assert.ok(!JSON.stringify(payload).includes('quota'));

  for (const result of [{ response: '' }, { response: '   ' }, {}, null, { response: 42 }]) {
    const env = makeEnv({ AI: makeAi({ result }) });
    await assertGenericError(await handleRequest(chatRequest(validBody()), env), 502);
  }
});

// ---------- tts: only Dilara and Farid ----------

function ttsRequest(body, { headers = {} } = {}) {
  return new Request('https://worker.example/tts', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json; charset=utf-8',
      Authorization: `Bearer ${TEST_SECRET}`,
      'CF-Connecting-IP': TEST_IP,
      ...headers,
    },
    body: typeof body === 'string' ? body : JSON.stringify(body),
  });
}

test('POST /tts synthesizes Dilara and Farid and returns mp3 bytes', async () => {
  for (const voice of ['fa-IR-DilaraNeural', 'fa-IR-FaridNeural']) {
    const seen = [];
    const response = await handleRequest(
      ttsRequest({ text: 'سلام Protector AI', voice, ratePercent: 100, pitchPercent: 100 }),
      makeEnv(),
      {
        ttsSynthesize: async (validated) => {
          seen.push(validated);
          return new Uint8Array([0xff, 0xfb, 1, 2, 3]);
        },
      },
    );
    assert.equal(response.status, 200);
    assert.equal(response.headers.get('content-type'), 'audio/mpeg');
    assert.equal(response.headers.get('x-protector-voice'), voice);
    assert.deepEqual([...new Uint8Array(await response.arrayBuffer())], [0xff, 0xfb, 1, 2, 3]);
    assert.equal(seen[0].voice, voice);
  }
});

test('POST /tts rejects every voice except Dilara and Farid', async () => {
  for (const voice of ['fa-IR-MusaNeural', 'fa-IR-KhadijehNeural', 'en-US-AvaNeural', 'en-US-BrianNeural', 'tiny-ava', '']) {
    const response = await handleRequest(
      ttsRequest({ text: 'سلام', voice }),
      makeEnv(),
      { ttsSynthesize: async () => new Uint8Array([1]) },
    );
    await assertGenericError(response, 400);
  }
});

test('POST /tts requires auth and enforces text length and field allowlist', async () => {
  const noAuth = await handleRequest(
    ttsRequest({ text: 'سلام', voice: 'fa-IR-DilaraNeural' }, { headers: { Authorization: 'Bearer wrong' } }),
    makeEnv(),
    { ttsSynthesize: async () => new Uint8Array([1]) },
  );
  await assertGenericError(noAuth, 401);

  const tooLong = await handleRequest(
    ttsRequest({ text: 'ا'.repeat(LIMITS.ttsMaxTextChars + 1), voice: 'fa-IR-FaridNeural' }),
    makeEnv(),
    { ttsSynthesize: async () => new Uint8Array([1]) },
  );
  await assertGenericError(tooLong, 400);

  const extraField = await handleRequest(
    ttsRequest({ text: 'سلام', voice: 'fa-IR-FaridNeural', url: 'https://169.254.169.254/' }),
    makeEnv(),
    { ttsSynthesize: async () => new Uint8Array([1]) },
  );
  await assertGenericError(extraField, 400);
});

test('POST /tts upstream failure is a generic Persian 502 without details', async () => {
  const response = await handleRequest(
    ttsRequest({ text: 'سلام', voice: 'fa-IR-DilaraNeural' }),
    makeEnv(),
    { ttsSynthesize: async () => { throw new Error('upstream secret detail'); } },
  );
  const payload = await assertGenericError(response, 502);
  assert.ok(!JSON.stringify(payload).includes('upstream secret detail'));
});

test('Sec-MS-GEC v2 token matches known Edge client outputs', async () => {
  const { edgeSecMsGec } = await import('../src/index.js');
  assert.equal(
    edgeSecMsGec(1700000000000),
    '2CD23A2CA0B2595A-F3C846C370E05F9CC83ACC5F995C5F5D87A4D0F14CE8936A0F902E64099E38A2',
  );
  assert.equal(
    edgeSecMsGec(1798765432000),
    '3207BECB33277B09-1628E79AE7BB665B147AFA69CAFE9AE727C23E6D7041426A95F717344287E994',
  );
});
