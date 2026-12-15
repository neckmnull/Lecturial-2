"use strict";

const { describe, it } = require("node:test");
const assert = require("node:assert/strict");

const { handler: naviAccessHandler } = require("./navi-access/index.js");
const { handler: refreshScheduleHandler } = require("./refresh-schedule/index.js");

// Capture true runtime originals once before any test mocks them.
const ORIGINAL_DATE_NOW = Date.now;
const ORIGINAL_GET_UTC_HOURS = Date.prototype.getUTCHours;
const ORIGINAL_CONSOLE_ERROR = console.error;

// ---------------------------------------------------------------------------
// Shared test harness helpers
// ---------------------------------------------------------------------------

const TEST_NAVI_URL = "https://storage.example.invalid/navi-pack-secret-object-9f8e7d.bin";
const TEST_NAVI_KEY = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
const TEST_SUPABASE_URL = "https://supabase.example.invalid";
const TEST_SUPABASE_KEY = "sb_publishable_test_key_only";
const TEST_REFRESHER_TOKEN = "refresher-secret-token-xyz";
const LKS_DASHBOARD_URL = "https://lks.siriusuniversity.ru/dashboard";
const VALID_DASHBOARD_HTML =
  '<html><body><div wire:initial-data="{&quot;id&quot;:&quot;1&quot;}"></div><nav id="user-notifications-menu"></nav></body></html>';

/**
 * Saves and restores globalThis.fetch and process.env unconditionally in t.after().
 * Returns a setter so multi-case tests can swap fetch behavior without stacking t.after() hooks.
 */
function setupEnvAndFetch(t, envOverrides, initialFetchMock) {
  const savedEnv = { ...process.env };
  const savedFetch = globalThis.fetch;

  for (const [key, value] of Object.entries(envOverrides)) {
    if (value === undefined) {
      delete process.env[key];
    } else {
      process.env[key] = value;
    }
  }
  if (initialFetchMock !== undefined) {
    globalThis.fetch = initialFetchMock;
  }

  t.after(() => {
    globalThis.fetch = savedFetch;
    for (const key of Object.keys(process.env)) {
      if (!(key in savedEnv)) {
        delete process.env[key];
      }
    }
    for (const [key, value] of Object.entries(savedEnv)) {
      process.env[key] = value;
    }
  });

  return {
    setFetch(fn) {
      globalThis.fetch = fn;
    },
    setEnv(key, value) {
      if (value === undefined) delete process.env[key];
      else process.env[key] = value;
    },
  };
}

/**
 * Pins Date.now() and Date.prototype.getUTCHours() for deterministic Moscow-time tests,
 * always restoring the true originals in t.after().
 */
function useClock(t, initialIso) {
  let fixedMs = Date.parse(initialIso);
  let fixedUtcHour = ORIGINAL_GET_UTC_HOURS.call(new Date(fixedMs));

  Date.now = () => fixedMs;
  Date.prototype.getUTCHours = function mockedGetUTCHours() {
    return fixedUtcHour;
  };

  t.after(() => {
    Date.now = ORIGINAL_DATE_NOW;
    Date.prototype.getUTCHours = ORIGINAL_GET_UTC_HOURS;
  });

  return {
    set(iso) {
      fixedMs = Date.parse(iso);
      fixedUtcHour = ORIGINAL_GET_UTC_HOURS.call(new Date(fixedMs));
    },
  };
}

/**
 * Captures and silences console.error during negative tests, restoring in t.after().
 */
function captureConsoleError(t) {
  const calls = [];
  console.error = (...args) => calls.push(args);
  t.after(() => {
    console.error = ORIGINAL_CONSOLE_ERROR;
  });
  return calls;
}

function makeNaviResponse({ status = 200, url = LKS_DASHBOARD_URL, html = VALID_DASHBOARD_HTML } = {}) {
  return {
    ok: status >= 200 && status < 300,
    status,
    url,
    headers: new Headers({ "content-type": "text/html; charset=utf-8" }),
    text: async () => html,
  };
}

function assertNoSecretLeak(res, secrets) {
  const serialized = JSON.stringify(res);
  for (const secret of secrets) {
    assert.ok(
      !serialized.includes(secret),
      `Response unexpectedly leaked sensitive value: ${secret.slice(0, 12)}...`,
    );
  }
}

function encodeHtmlAttr(str) {
  return str
    .replaceAll("&", "&amp;")
    .replaceAll('"', "&quot;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;");
}

function makeLivewireInitialHtml({
  fingerprint = { id: "fp-1", name: "main-grid", locale: "ru", path: "/", method: "GET" },
  serverMemo = { checksum: "chk-0", data: { date: "14.05.2026", events: {} } },
  token = "csrf-token-initial",
} = {}) {
  const initialJson = encodeHtmlAttr(JSON.stringify({ fingerprint, serverMemo }));
  return `<!doctype html><html><head><script>window.livewire_token = '${token}';</script></head><body><div wire:initial-data="${initialJson}"></div></body></html>`;
}

function makeHttpResponse(body, { status = 200, headers = [] } = {}) {
  const hdrs = new Headers(headers);
  const textBody = typeof body === "string" ? body : JSON.stringify(body);
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: hdrs,
    text: async () => textBody,
    json: async () => JSON.parse(textBody),
  };
}

function sortCanonical(value) {
  if (Array.isArray(value)) return value.map(sortCanonical);
  if (value && typeof value === "object") {
    return Object.fromEntries(
      Object.keys(value)
        .sort()
        .map((k) => [k, sortCanonical(value[k])]),
    );
  }
  return value;
}

async function sha256Hex(text) {
  const digest = await crypto.subtle.digest("SHA-256", Buffer.from(text, "utf8"));
  return Buffer.from(digest).toString("hex");
}

function addDaysIso(iso, days) {
  const d = new Date(`${iso}T00:00:00Z`);
  d.setUTCDate(d.getUTCDate() + days);
  return d.toISOString().slice(0, 10);
}

function isoToSiteDate(iso) {
  const [y, m, d] = iso.split("-");
  return `${d}.${m}.${y}`;
}

async function generateSigningKeyPair() {
  const keyPair = await crypto.subtle.generateKey(
    { name: "ECDSA", namedCurve: "P-256" },
    true,
    ["sign", "verify"],
  );
  const privateJwk = await crypto.subtle.exportKey("jwk", keyPair.privateKey);
  return { keyPair, privateJwk, privateJwkJson: JSON.stringify(privateJwk) };
}

// ===========================================================================
// 1. yandex/navi-access/index.js
// ===========================================================================

describe("yandex/navi-access/index.js — unit & offensive security", () => {
  it("rejects non-POST HTTP methods (GET, PUT, DELETE, PATCH, HEAD, OPTIONS, lowercase post) with 405 and Cache-Control: no-store", async (t) => {
    let fetchCalls = 0;
    setupEnvAndFetch(
      t,
      { NAVI_URL: TEST_NAVI_URL, NAVI_KEY: TEST_NAVI_KEY },
      async () => {
        fetchCalls++;
        return makeNaviResponse();
      },
    );

    for (const method of ["GET", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "post"]) {
      const res = await naviAccessHandler({
        httpMethod: method,
        body: JSON.stringify({ lks: "session=valid" }),
      });

      assert.equal(res.statusCode, 405, `expected 405 for ${method}`);
      assert.equal(res.headers["Cache-Control"], "no-store");
      assert.equal(res.headers["Content-Type"], "application/json");
      assert.deepEqual(JSON.parse(res.body), { error: "POST only" });
      assertNoSecretLeak(res, [TEST_NAVI_URL, TEST_NAVI_KEY, "session=valid"]);
    }

    assert.equal(fetchCalls, 0, "fetch must never be called for non-POST requests");
  });

  it("accepts plain JSON body and isBase64Encoded: true base64 JSON body", async (t) => {
    const seenRequests = [];
    setupEnvAndFetch(
      t,
      { NAVI_URL: TEST_NAVI_URL, NAVI_KEY: TEST_NAVI_KEY },
      async (url, init) => {
        seenRequests.push({ url, init });
        return makeNaviResponse();
      },
    );

    const plainCookie = "XSRF-TOKEN=plain123; lks_session=abc456";
    const plainRes = await naviAccessHandler({
      httpMethod: "POST",
      isBase64Encoded: false,
      body: JSON.stringify({ lks: plainCookie }),
    });
    assert.equal(plainRes.statusCode, 200);
    assert.equal(plainRes.headers["Cache-Control"], "no-store");
    assert.deepEqual(JSON.parse(plainRes.body), { url: TEST_NAVI_URL, key: TEST_NAVI_KEY });

    const b64Cookie = "XSRF-TOKEN=b64_789; lks_session=def012";
    const b64Body = Buffer.from(JSON.stringify({ lks: b64Cookie }), "utf8").toString("base64");
    const b64Res = await naviAccessHandler({
      httpMethod: "POST",
      isBase64Encoded: true,
      body: b64Body,
    });
    assert.equal(b64Res.statusCode, 200);
    assert.equal(b64Res.headers["Cache-Control"], "no-store");
    assert.deepEqual(JSON.parse(b64Res.body), { url: TEST_NAVI_URL, key: TEST_NAVI_KEY });

    assert.equal(seenRequests.length, 2);
    assert.equal(seenRequests[0].init.headers.Cookie, plainCookie);
    assert.equal(seenRequests[1].init.headers.Cookie, b64Cookie);
  });

  it("rejects malformed JSON, JSON null, JSON [], missing/empty lks with 400 without calling fetch", async (t) => {
    let fetchCalls = 0;
    setupEnvAndFetch(
      t,
      { NAVI_URL: TEST_NAVI_URL, NAVI_KEY: TEST_NAVI_KEY },
      async () => {
        fetchCalls++;
        return makeNaviResponse();
      },
    );

    const invalidEvents = [
      { label: "malformed JSON", event: { httpMethod: "POST", body: "{not-json" } },
      { label: "truncated JSON", event: { httpMethod: "POST", body: '{"lks":"abc' } },
      {
        label: "malformed base64 JSON",
        event: { httpMethod: "POST", isBase64Encoded: true, body: Buffer.from("{bad").toString("base64") },
      },
      { label: "empty base64 body", event: { httpMethod: "POST", isBase64Encoded: true, body: "" } },
      { label: "JSON null", event: { httpMethod: "POST", body: "null" } },
      { label: "JSON array []", event: { httpMethod: "POST", body: "[]" } },
      { label: "empty object {}", event: { httpMethod: "POST", body: "{}" } },
      { label: "missing body", event: { httpMethod: "POST" } },
      { label: "empty string body", event: { httpMethod: "POST", body: "" } },
      { label: "empty lks string", event: { httpMethod: "POST", body: JSON.stringify({ lks: "" }) } },
      { label: "null lks", event: { httpMethod: "POST", body: JSON.stringify({ lks: null }) } },
      { label: "false lks", event: { httpMethod: "POST", body: JSON.stringify({ lks: false }) } },
      { label: "zero lks", event: { httpMethod: "POST", body: JSON.stringify({ lks: 0 }) } },
    ];

    for (const { label, event } of invalidEvents) {
      const res = await naviAccessHandler(event);
      assert.equal(res.statusCode, 400, `expected 400 for ${label}`);
      assert.equal(res.headers["Cache-Control"], "no-store");
      assert.equal(res.headers["Content-Type"], "application/json");
      assertNoSecretLeak(res, [TEST_NAVI_URL, TEST_NAVI_KEY]);
    }

    assert.equal(fetchCalls, 0, "fetch must never be called on malformed/empty requests");
  });

  it("blocks HTTP header / CRLF injection, control chars, non-ASCII, and >8192-byte cookies BEFORE fetch", async (t) => {
    let fetchCalls = 0;
    setupEnvAndFetch(
      t,
      { NAVI_URL: TEST_NAVI_URL, NAVI_KEY: TEST_NAVI_KEY },
      async () => {
        fetchCalls++;
        return makeNaviResponse();
      },
    );

    const maliciousCookies = [
      { label: "CRLF request smuggling", cookie: "sid=1\r\nX-Injected: evil\r\n\r\nGET /admin HTTP/1.1" },
      { label: "bare CR (\\r)", cookie: "sid=1\rX-Smuggled: 1" },
      { label: "bare LF (\\n)", cookie: "sid=1\nX-Smuggled: 1" },
      { label: "NUL byte (\\x00)", cookie: "sid=1\x00admin=true" },
      { label: "control char \\x1f", cookie: "sid=1\x1fvalue" },
      { label: "tab char \\x09", cookie: "sid=1\tvalue" },
      { label: "DEL char \\x7f", cookie: "sid=1\x7f" },
      { label: "Cyrillic non-ASCII", cookie: "сессия=1" },
      { label: "mixed ASCII + Cyrillic", cookie: "sid=abc; имя=тест" },
      { label: "high-bit Latin-1 \\x80", cookie: "sid=1\u0080" },
      { label: "Unicode CRLF truncation payload", cookie: "sid=1\u010d\u010aX-Evil: 1" },
      { label: "Unicode line separator \\u2028", cookie: "sid=1\u2028X-Evil: 1" },
      { label: "oversized 8193 bytes", cookie: "s=" + "a".repeat(8191) },
    ];

    for (const { label, cookie } of maliciousCookies) {
      const res = await naviAccessHandler({
        httpMethod: "POST",
        body: JSON.stringify({ lks: cookie }),
      });

      assert.equal(res.statusCode, 400, `expected 400 for ${label}`);
      assert.equal(res.headers["Cache-Control"], "no-store");
      assert.deepEqual(JSON.parse(res.body), { error: "no session" });
      assertNoSecretLeak(res, [TEST_NAVI_URL, TEST_NAVI_KEY]);

      // Base64 encoding must not bypass header-injection validation either.
      const b64Res = await naviAccessHandler({
        httpMethod: "POST",
        isBase64Encoded: true,
        body: Buffer.from(JSON.stringify({ lks: cookie }), "utf8").toString("base64"),
      });
      assert.equal(b64Res.statusCode, 400, `expected 400 for base64 ${label}`);
      assert.equal(b64Res.headers["Cache-Control"], "no-store");
      assert.deepEqual(JSON.parse(b64Res.body), { error: "no session" });
      assertNoSecretLeak(b64Res, [TEST_NAVI_URL, TEST_NAVI_KEY]);
    }

    assert.equal(fetchCalls, 0, "fetch must NEVER be called for any rejected cookie payload");
  });

  it("accepts an exact 8192-byte printable ASCII cookie (including 0x20 and 0x7e boundaries)", async (t) => {
    let capturedCookie = null;
    setupEnvAndFetch(
      t,
      { NAVI_URL: TEST_NAVI_URL, NAVI_KEY: TEST_NAVI_KEY },
      async (url, init) => {
        capturedCookie = init.headers.Cookie;
        return makeNaviResponse();
      },
    );

    const maxValidCookie = "sid=" + "a".repeat(8186) + " ~";
    assert.equal(maxValidCookie.length, 8192);

    const res = await naviAccessHandler({
      httpMethod: "POST",
      body: JSON.stringify({ lks: maxValidCookie }),
    });

    assert.equal(res.statusCode, 200);
    assert.equal(capturedCookie, maxValidCookie);
    assert.deepEqual(JSON.parse(res.body), { url: TEST_NAVI_URL, key: TEST_NAVI_KEY });
  });

  it("returns 403 without leaking secrets when LKS redirects to /login", async (t) => {
    const cookie = "lks_session=expired-token-secret";
    const env = setupEnvAndFetch(t, { NAVI_URL: TEST_NAVI_URL, NAVI_KEY: TEST_NAVI_KEY });

    for (const loginUrl of [
      "https://lks.siriusuniversity.ru/login",
      "https://lks.siriusuniversity.ru/login?redirect=%2Fdashboard",
    ]) {
      env.setFetch(async () =>
        makeNaviResponse({ status: 200, url: loginUrl, html: VALID_DASHBOARD_HTML }),
      );

      const res = await naviAccessHandler({
        httpMethod: "POST",
        body: JSON.stringify({ lks: cookie }),
      });

      assert.equal(res.statusCode, 403);
      assert.equal(res.headers["Cache-Control"], "no-store");
      assert.deepEqual(JSON.parse(res.body), { error: "not signed in" });
      assertNoSecretLeak(res, [TEST_NAVI_URL, TEST_NAVI_KEY, cookie]);
    }
  });

  it("returns 403 without leaking secrets when LKS returns HTTP 500 or 401", async (t) => {
    const cookie = "lks_session=bad-status-secret";
    const env = setupEnvAndFetch(t, { NAVI_URL: TEST_NAVI_URL, NAVI_KEY: TEST_NAVI_KEY });

    for (const status of [500, 401, 403, 503]) {
      env.setFetch(async () =>
        makeNaviResponse({ status, url: LKS_DASHBOARD_URL, html: VALID_DASHBOARD_HTML }),
      );

      const res = await naviAccessHandler({
        httpMethod: "POST",
        body: JSON.stringify({ lks: cookie }),
      });

      assert.equal(res.statusCode, 403, `expected 403 when upstream returns HTTP ${status}`);
      assert.equal(res.headers["Cache-Control"], "no-store");
      assert.deepEqual(JSON.parse(res.body), { error: "not signed in" });
      assertNoSecretLeak(res, [TEST_NAVI_URL, TEST_NAVI_KEY, cookie]);
    }
  });

  it("returns 403 without leaking secrets on HTTP 200 maintenance page missing required dashboard markers", async (t) => {
    const cookie = "lks_session=maintenance-secret";
    const env = setupEnvAndFetch(t, { NAVI_URL: TEST_NAVI_URL, NAVI_KEY: TEST_NAVI_KEY });

    const badPages = [
      { label: "empty page", html: "" },
      { label: "maintenance page missing both", html: "<html><body>Site under maintenance</body></html>" },
      {
        label: "missing user-notifications-menu",
        html: '<html><body><div wire:initial-data="{}"></div></body></html>',
      },
      {
        label: "missing wire:initial-data",
        html: '<html><body><nav id="user-notifications-menu"></nav></body></html>',
      },
    ];

    for (const { label, html } of badPages) {
      env.setFetch(async () => makeNaviResponse({ status: 200, url: LKS_DASHBOARD_URL, html }));

      const res = await naviAccessHandler({
        httpMethod: "POST",
        body: JSON.stringify({ lks: cookie }),
      });

      assert.equal(res.statusCode, 403, `expected 403 for ${label}`);
      assert.equal(res.headers["Cache-Control"], "no-store");
      assert.deepEqual(JSON.parse(res.body), { error: "not signed in" });
      assertNoSecretLeak(res, [TEST_NAVI_URL, TEST_NAVI_KEY, cookie]);
    }
  });

  it("returns 502 without leaking secrets on network error or AbortError / TimeoutError", async (t) => {
    const cookie = "lks_session=timeout-secret";
    const env = setupEnvAndFetch(t, { NAVI_URL: TEST_NAVI_URL, NAVI_KEY: TEST_NAVI_KEY });

    for (const err of [
      new TypeError("fetch failed: ECONNREFUSED 10.0.0.1:443"),
      new DOMException("The operation was aborted", "AbortError"),
      new DOMException("The operation timed out", "TimeoutError"),
    ]) {
      env.setFetch(async () => {
        throw err;
      });

      const res = await naviAccessHandler({
        httpMethod: "POST",
        body: JSON.stringify({ lks: cookie }),
      });

      assert.equal(res.statusCode, 502);
      assert.equal(res.headers["Cache-Control"], "no-store");
      assert.deepEqual(JSON.parse(res.body), { error: "lks unreachable" });
      assertNoSecretLeak(res, [TEST_NAVI_URL, TEST_NAVI_KEY, cookie, "ECONNREFUSED", "10.0.0.1"]);
    }
  });

  it("returns 200 with {url, key}, Cache-Control: no-store, and never echoes student LKS cookie", async (t) => {
    const studentCookie = "XSRF-TOKEN=super-secret-csrf; laravel_session=student-private-cookie-999";
    let fetchCall = null;

    setupEnvAndFetch(
      t,
      { NAVI_URL: TEST_NAVI_URL, NAVI_KEY: TEST_NAVI_KEY },
      async (url, init) => {
        fetchCall = { url, init };
        return makeNaviResponse({ status: 200, url: LKS_DASHBOARD_URL, html: VALID_DASHBOARD_HTML });
      },
    );

    const res = await naviAccessHandler({
      httpMethod: "POST",
      body: JSON.stringify({ lks: studentCookie }),
    });

    assert.equal(res.statusCode, 200);
    assert.equal(res.headers["Content-Type"], "application/json");
    assert.equal(res.headers["Cache-Control"], "no-store");
    assert.deepEqual(JSON.parse(res.body), { url: TEST_NAVI_URL, key: TEST_NAVI_KEY });

    assertNoSecretLeak(res, [studentCookie, "super-secret-csrf", "student-private-cookie-999"]);

    assert.equal(fetchCall.url, LKS_DASHBOARD_URL);
    assert.equal(fetchCall.init.redirect, "follow");
    assert.equal(fetchCall.init.headers.Cookie, studentCookie);
    assert.match(fetchCall.init.headers["User-Agent"], /^Lecturial\//);
    assert.ok(fetchCall.init.signal instanceof AbortSignal, "must pass an AbortSignal timeout");
  });

  it("[empirical characterization] signedIn() rejects a redirect that ends on another origin (navi-access/index.js)", async (t) => {
    setupEnvAndFetch(
      t,
      { NAVI_URL: TEST_NAVI_URL, NAVI_KEY: TEST_NAVI_KEY },
      async () =>
        makeNaviResponse({
          status: 200,
          url: "https://evil.example.invalid/dashboard",
          html: VALID_DASHBOARD_HTML,
        }),
    );

    const res = await naviAccessHandler({
      httpMethod: "POST",
      body: JSON.stringify({ lks: "session=any" }),
    });

    // Fixed: the final origin must be the LKS one.
    assert.equal(res.statusCode, 403);
    assert.ok(!res.body.includes(TEST_NAVI_KEY));
  });

  it("[empirical characterization] non-string and whitespace-only lks are refused before any fetch (navi-access/index.js)", async (t) => {
    const sentCookies = [];
    setupEnvAndFetch(
      t,
      { NAVI_URL: TEST_NAVI_URL, NAVI_KEY: TEST_NAVI_KEY },
      async (url, init) => {
        sentCookies.push(init.headers.Cookie);
        return makeNaviResponse({ status: 401 });
      },
    );

    for (const payload of [{ lks: { nested: 1 } }, { lks: 12345 }, { lks: "   " }]) {
      const res = await naviAccessHandler({
        httpMethod: "POST",
        body: JSON.stringify(payload),
      });
      // Fixed: refused as a bad request, never forwarded to LKS.
      assert.equal(res.statusCode, 400);
    }

    assert.deepEqual(sentCookies, []);
  });
});

// ===========================================================================
// 2. yandex/refresh-schedule/index.js
// ===========================================================================

describe("yandex/refresh-schedule/index.js — unit & offensive security", () => {
  it("skips execution during Moscow night window (01:00..05:59 MSK) without calling fetch", async (t) => {
    let fetchCalls = 0;
    setupEnvAndFetch(
      t,
      {
        DRY_RUN: undefined,
        SUPABASE_URL: TEST_SUPABASE_URL,
        SUPABASE_KEY: TEST_SUPABASE_KEY,
        REFRESHER_TOKEN: TEST_REFRESHER_TOKEN,
      },
      async () => {
        fetchCalls++;
        throw new Error("fetch must not be called during night window");
      },
    );

    const clock = useClock(t, "2026-05-14T22:30:00Z");

    // UTC 22, 23, 00, 01, 02 -> MSK 01, 02, 03, 04, 05.
    for (const utcHour of [22, 23, 0, 1, 2]) {
      const hh = String(utcHour).padStart(2, "0");
      clock.set(`2026-05-14T${hh}:30:00Z`);

      const res = await refreshScheduleHandler({});
      assert.equal(res.statusCode, 200);
      assert.equal(res.body, '{"skipped":"night"}', `expected night skip for UTC hour ${utcHour}`);
    }

    assert.equal(fetchCalls, 0, "fetch must never be called during 01:00..05:59 MSK");
  });

  it("runs normally at night-window boundaries (00:00 MSK and 06:00 MSK)", async (t) => {
    const rpcNames = [];
    setupEnvAndFetch(
      t,
      {
        DRY_RUN: undefined,
        SUPABASE_URL: TEST_SUPABASE_URL,
        SUPABASE_KEY: TEST_SUPABASE_KEY,
        REFRESHER_TOKEN: TEST_REFRESHER_TOKEN,
      },
      async (url) => {
        rpcNames.push(url.split("/rpc/")[1]);
        return makeHttpResponse([]);
      },
    );

    const clock = useClock(t, "2026-05-14T21:00:00Z");

    // UTC 21 -> 00:00 MSK; UTC 03 -> 06:00 MSK.
    for (const utcHour of [21, 3]) {
      const hh = String(utcHour).padStart(2, "0");
      clock.set(`2026-05-14T${hh}:00:00Z`);

      const res = await refreshScheduleHandler({});
      assert.equal(res.statusCode, 200);
      assert.deepEqual(JSON.parse(res.body), { refreshed: [] });
    }

    assert.deepEqual(rpcNames, ["refresher_stale_groups", "refresher_stale_groups"]);
  });

  it("DRY_RUN mode runs Livewire open(), exists(), weeks() and writes nothing to Supabase", async (t) => {
    // 03:00 MSK (night window) to also prove DRY_RUN bypasses night skip and needs no Supabase/SIGNING_KEY.
    useClock(t, "2026-05-14T00:00:00Z");

    const livewireActions = [];
    const supabaseCalls = [];
    let currentMonday = "2026-05-11";

    setupEnvAndFetch(
      t,
      {
        DRY_RUN: "К0109-23/1",
        SUPABASE_URL: TEST_SUPABASE_URL,
        SUPABASE_KEY: TEST_SUPABASE_KEY,
        REFRESHER_TOKEN: TEST_REFRESHER_TOKEN,
        SIGNING_KEY: undefined,
      },
      async (url, init) => {
        if (url.startsWith(TEST_SUPABASE_URL)) {
          supabaseCalls.push({ url, init });
          throw new Error("DRY_RUN must never contact Supabase");
        }
        if (url === "https://schedule.siriusuniversity.ru/") {
          livewireActions.push("open");
          return makeHttpResponse(makeLivewireInitialHtml(), {
            headers: [["set-cookie", "laravel_session=dry1; Path=/"]],
          });
        }
        if (url === "https://schedule.siriusuniversity.ru/livewire/message/main-grid") {
          const upd = JSON.parse(init.body).updates[0];
          if (upd.type === "syncInput" && upd.payload.name === "search") {
            livewireActions.push(`exists:${upd.payload.value}`);
            return makeHttpResponse({
              effects: { html: '<div data-group="К0109-23/1">К0109-23/1</div>' },
              serverMemo: { checksum: "chk-1", data: {} },
            });
          }
          if (upd.type === "callMethod") {
            const { method, params } = upd.payload;
            livewireActions.push(`call:${method}:${params.join(",")}`);
            if (method === "set") currentMonday = "2026-05-11";
            else if (method === "minusWeek") currentMonday = addDaysIso(currentMonday, -7);
            else if (method === "addWeek") currentMonday = addDaysIso(currentMonday, 7);
            return makeHttpResponse({
              effects: {},
              serverMemo: {
                checksum: `chk-${currentMonday}`,
                data: {
                  date: isoToSiteDate(currentMonday),
                  events: { [currentMonday]: [{ subject: "Math", week: currentMonday }] },
                },
              },
            });
          }
        }
        throw new Error(`Unexpected fetch URL: ${url}`);
      },
    );

    const res = await refreshScheduleHandler({});
    assert.equal(res.statusCode, 200);
    assert.equal(supabaseCalls.length, 0, "DRY_RUN must never call refresher_publish or refresher_drop");

    assert.deepEqual(livewireActions, [
      "open",
      "exists:К0109-23/1",
      "call:set:К0109-23/1",
      "call:minusWeek:",
      "call:addWeek:",
      "call:addWeek:",
      "call:addWeek:",
    ]);

    assert.deepEqual(JSON.parse(res.body), {
      group: "К0109-23/1",
      exists: true,
      weeks: ["2026-05-04: 1", "2026-05-11: 1", "2026-05-18: 1", "2026-05-25: 1"],
    });

    // Also verify DRY_RUN for a non-existent group stops after exists() and skips weeks() + Supabase.
    livewireActions.length = 0;
    process.env.DRY_RUN = "NONEXISTENT-GROUP";
    const missingRes = await refreshScheduleHandler({});
    assert.equal(missingRes.statusCode, 200);
    assert.equal(supabaseCalls.length, 0);
    assert.deepEqual(livewireActions, ["open", "exists:NONEXISTENT-GROUP"]);
    assert.deepEqual(JSON.parse(missingRes.body), {
      group: "NONEXISTENT-GROUP",
      exists: false,
      weeks: [],
    });
  });

  it("drops made-up unrefreshed group via refresher_drop without calling weeks() or refresher_publish", async (t) => {
    useClock(t, "2026-05-14T10:00:00Z");
    const { privateJwkJson } = await generateSigningKeyPair();

    const rpcCalls = [];
    const livewireUpdates = [];

    setupEnvAndFetch(
      t,
      {
        DRY_RUN: undefined,
        SUPABASE_URL: TEST_SUPABASE_URL,
        SUPABASE_KEY: TEST_SUPABASE_KEY,
        REFRESHER_TOKEN: TEST_REFRESHER_TOKEN,
        SIGNING_KEY: privateJwkJson,
      },
      async (url, init) => {
        if (url.startsWith(`${TEST_SUPABASE_URL}/rest/v1/rpc/`)) {
          const name = url.slice(`${TEST_SUPABASE_URL}/rest/v1/rpc/`.length);
          const body = JSON.parse(init.body);
          rpcCalls.push({ name, body, headers: init.headers });
          if (name === "refresher_stale_groups") {
            return makeHttpResponse([{ group_name: "FAKE-DOS-999", refreshed_at: null }]);
          }
          if (name === "refresher_drop") {
            return makeHttpResponse("");
          }
          throw new Error(`Unexpected RPC in made-up group test: ${name}`);
        }
        if (url === "https://schedule.siriusuniversity.ru/") {
          return makeHttpResponse(makeLivewireInitialHtml());
        }
        if (url === "https://schedule.siriusuniversity.ru/livewire/message/main-grid") {
          const upd = JSON.parse(init.body).updates[0];
          livewireUpdates.push(upd);
          if (upd.type === "syncInput" && upd.payload.name === "search") {
            // Return only a substring lookalike — exact match must reject it.
            return makeHttpResponse({
              effects: {
                html: '<li data-group="FAKE-DOS-999-SUBSTRING"></li><li data-group="К0109-23/1"></li>',
              },
              serverMemo: { checksum: "chk-search", data: {} },
            });
          }
          throw new Error(`weeks() must never be invoked for non-existent group (got ${upd.type})`);
        }
        throw new Error(`Unexpected fetch URL: ${url}`);
      },
    );

    const res = await refreshScheduleHandler({});
    assert.equal(res.statusCode, 200);
    assert.deepEqual(JSON.parse(res.body), {
      refreshed: [],
      dropped: ["FAKE-DOS-999"],
      failed: [],
    });

    assert.equal(livewireUpdates.length, 1);
    assert.equal(livewireUpdates[0].type, "syncInput");
    assert.equal(livewireUpdates[0].payload.name, "search");
    assert.equal(livewireUpdates[0].payload.value, "FAKE-DOS-999");

    assert.deepEqual(
      rpcCalls.map((c) => c.name),
      ["refresher_stale_groups", "refresher_drop"],
    );
    assert.deepEqual(rpcCalls[1].body, {
      p_token: TEST_REFRESHER_TOKEN,
      p_group: "FAKE-DOS-999",
    });
    assert.equal(rpcCalls[1].headers.apikey, TEST_SUPABASE_KEY);
  });

  it("refreshes a first-time valid group (refreshed_at: null) after exists() confirms exact match, never calling refresher_drop", async (t) => {
    useClock(t, "2026-05-14T10:00:00Z");
    const { privateJwkJson } = await generateSigningKeyPair();

    const rpcNames = [];
    const livewireSeq = [];
    let currentMonday = "2026-05-11";

    setupEnvAndFetch(
      t,
      {
        DRY_RUN: undefined,
        SUPABASE_URL: TEST_SUPABASE_URL,
        SUPABASE_KEY: TEST_SUPABASE_KEY,
        REFRESHER_TOKEN: TEST_REFRESHER_TOKEN,
        SIGNING_KEY: privateJwkJson,
      },
      async (url, init) => {
        if (url.startsWith(`${TEST_SUPABASE_URL}/rest/v1/rpc/`)) {
          const name = url.slice(`${TEST_SUPABASE_URL}/rest/v1/rpc/`.length);
          rpcNames.push(name);
          if (name === "refresher_stale_groups") {
            return makeHttpResponse([{ group_name: "NEW-VALID-1", refreshed_at: null }]);
          }
          if (name === "refresher_overrides") return makeHttpResponse([]);
          if (name === "refresher_publish") return makeHttpResponse("");
          throw new Error(`Unexpected RPC: ${name}`);
        }
        if (url === "https://schedule.siriusuniversity.ru/") {
          return makeHttpResponse(makeLivewireInitialHtml());
        }
        if (url === "https://schedule.siriusuniversity.ru/livewire/message/main-grid") {
          const upd = JSON.parse(init.body).updates[0];
          if (upd.type === "syncInput") {
            livewireSeq.push(`exists:${upd.payload.value}`);
            return makeHttpResponse({
              effects: { html: '<li data-group="NEW-VALID-1"></li>' },
              serverMemo: { checksum: "chk-exists", data: {} },
            });
          }
          const { method } = upd.payload;
          livewireSeq.push(method);
          if (method === "set") currentMonday = "2026-05-11";
          else if (method === "minusWeek") currentMonday = addDaysIso(currentMonday, -7);
          else if (method === "addWeek") currentMonday = addDaysIso(currentMonday, 7);
          return makeHttpResponse({
            effects: {},
            serverMemo: { checksum: "chk-w", data: { date: isoToSiteDate(currentMonday), events: {} } },
          });
        }
        throw new Error(`Unexpected URL: ${url}`);
      },
    );

    const res = await refreshScheduleHandler({});
    assert.equal(res.statusCode, 200);
    assert.deepEqual(JSON.parse(res.body), {
      refreshed: ["NEW-VALID-1"],
      dropped: [],
      failed: [],
    });
    assert.deepEqual(livewireSeq, ["exists:NEW-VALID-1", "set", "minusWeek", "addWeek", "addWeek", "addWeek"]);
    assert.deepEqual(rpcNames, ["refresher_stale_groups", "refresher_overrides", "refresher_publish"]);
  });

  it("performs full 4-week refresh, strips override metadata, signs with ECDSA P-256, and hashes canonical JSON", async (t) => {
    // 2026-05-14T10:00:00Z = Thursday 13:00 MSK -> current Monday = 2026-05-11 -> 4 weeks:
    // 2026-05-04, 2026-05-11, 2026-05-18, 2026-05-25 (ending Sunday 2026-05-31).
    useClock(t, "2026-05-14T10:00:00Z");

    const { keyPair, privateJwk, privateJwkJson } = await generateSigningKeyPair();

    // Intentionally unsorted nested keys to verify canonical JSON hashing.
    const eventsByWeek = {
      "2026-05-04": {
        "2026-05-06": [{ room: "305", subject: "Algorithms", meta: { z: 2, a: 1 } }],
        "2026-05-04": [{ time: "09:00", subject: "Algebra", flags: [{ b: true, a: false }] }],
      },
      "2026-05-11": {
        "2026-05-14": [{ teacher: "Ivanov", subject: "Security", pair: 2 }],
      },
      "2026-05-18": {},
      "2026-05-25": {
        "2026-05-29": [{ room: "101", subject: "Crypto", pair: 1 }],
      },
    };

    const overridesFromDb = [
      {
        date: "2026-05-05",
        pair: 1,
        room: "404",
        note: "Moved",
        created_by: "curator-alice@siriusuniversity.ru",
        updated_at: "2026-05-10T09:15:00Z",
      },
      {
        date: "2026-05-14",
        pair: 2,
        room: "210",
        note: "Canceled",
        created_by: "curator-bob@siriusuniversity.ru",
        updated_at: "2026-05-13T18:30:00Z",
      },
      {
        // Exact upper-bound Sunday of week 4 ("2026-05-25" + 6 days = "2026-05-31")
        date: "2026-05-31",
        pair: 3,
        room: "500",
        note: "Exam prep",
        created_by: "curator-carol@siriusuniversity.ru",
        updated_at: "2026-05-14T07:00:00Z",
      },
      {
        // Outside the 4-week range: must not appear in any week payload
        date: "2026-06-01",
        pair: 1,
        room: "999",
        note: "Out of range",
        created_by: "curator-dave@siriusuniversity.ru",
        updated_at: "2026-05-14T08:00:00Z",
      },
    ];

    let currentMonday = "2026-05-11";
    const livewireCookiesSent = [];
    const livewireMethods = [];
    const fetchSignals = [];
    let overridesArgs = null;
    let publishArgs = null;

    setupEnvAndFetch(
      t,
      {
        DRY_RUN: undefined,
        SUPABASE_URL: TEST_SUPABASE_URL,
        SUPABASE_KEY: TEST_SUPABASE_KEY,
        REFRESHER_TOKEN: TEST_REFRESHER_TOKEN,
        SIGNING_KEY: privateJwkJson,
      },
      async (url, init) => {
        fetchSignals.push({ url, hasSignal: Boolean(init?.signal) });

        if (url === `${TEST_SUPABASE_URL}/rest/v1/rpc/refresher_stale_groups`) {
          const body = JSON.parse(init.body);
          assert.equal(init.headers.apikey, TEST_SUPABASE_KEY);
          assert.equal(body.p_token, TEST_REFRESHER_TOKEN);
          return makeHttpResponse([
            { group_name: "К0109-23/1", refreshed_at: "2026-05-14T08:00:00Z" },
          ]);
        }
        if (url === `${TEST_SUPABASE_URL}/rest/v1/rpc/refresher_overrides`) {
          overridesArgs = JSON.parse(init.body);
          assert.equal(init.headers.apikey, TEST_SUPABASE_KEY);
          assert.equal(overridesArgs.p_token, TEST_REFRESHER_TOKEN);
          return makeHttpResponse(overridesFromDb);
        }
        if (url === `${TEST_SUPABASE_URL}/rest/v1/rpc/refresher_publish`) {
          publishArgs = JSON.parse(init.body);
          assert.equal(init.headers.apikey, TEST_SUPABASE_KEY);
          assert.equal(publishArgs.p_token, TEST_REFRESHER_TOKEN);
          assert.ok(!init.body.includes(privateJwk.d), "private key material leaked in publish request");
          return makeHttpResponse("");
        }
        if (url === "https://schedule.siriusuniversity.ru/") {
          return makeHttpResponse(makeLivewireInitialHtml({ token: "csrf-livewire-xyz" }), {
            headers: [
              ["set-cookie", "XSRF-TOKEN=xsrf-v1; Path=/; SameSite=Lax"],
              ["set-cookie", "laravel_session=sess-v1; Path=/; HttpOnly"],
            ],
          });
        }
        if (url === "https://schedule.siriusuniversity.ru/livewire/message/main-grid") {
          assert.equal(init.headers["X-CSRF-TOKEN"], "csrf-livewire-xyz");
          assert.equal(init.headers["X-Livewire"], "true");
          assert.equal(init.headers.Referer, "https://schedule.siriusuniversity.ru/");
          livewireCookiesSent.push(init.headers.Cookie);

          const upd = JSON.parse(init.body).updates[0];
          assert.equal(upd.type, "callMethod");
          livewireMethods.push(upd.payload.method);

          if (upd.payload.method === "set") {
            assert.deepEqual(upd.payload.params, ["К0109-23/1"]);
            currentMonday = "2026-05-11";
          } else if (upd.payload.method === "minusWeek") {
            currentMonday = addDaysIso(currentMonday, -7);
          } else if (upd.payload.method === "addWeek") {
            currentMonday = addDaysIso(currentMonday, 7);
          }

          return makeHttpResponse(
            {
              effects: {},
              serverMemo: {
                checksum: `chk-${currentMonday}`,
                data: {
                  date: isoToSiteDate(currentMonday),
                  events: eventsByWeek[currentMonday],
                },
              },
            },
            {
              headers: [["set-cookie", `laravel_session=sess-after-${upd.payload.method}; Path=/`]],
            },
          );
        }
        throw new Error(`Unexpected fetch URL: ${url}`);
      },
    );

    const res = await refreshScheduleHandler({});
    assert.equal(res.statusCode, 200);
    assert.deepEqual(JSON.parse(res.body), {
      refreshed: ["К0109-23/1"],
      dropped: [],
      failed: [],
    });
    assertNoSecretLeak(res, [privateJwk.d, TEST_REFRESHER_TOKEN, TEST_SUPABASE_KEY]);

    // Fixed: every fetch() in refresh-schedule carries an AbortSignal timeout.
    assert.ok(fetchSignals.every((f) => f.hasSignal === true));

    // Livewire week walk: set -> minusWeek (WEEKS_BACK=1) -> addWeek x3 (4 weeks total).
    assert.deepEqual(livewireMethods, ["set", "minusWeek", "addWeek", "addWeek", "addWeek"]);

    // Cookie jar propagation and rotation across Livewire POSTs.
    assert.equal(livewireCookiesSent[0], "XSRF-TOKEN=xsrf-v1; laravel_session=sess-v1");
    assert.equal(livewireCookiesSent[1], "XSRF-TOKEN=xsrf-v1; laravel_session=sess-after-set");

    // Overrides query range covers week 0 Monday through week 3 Sunday.
    assert.deepEqual(overridesArgs, {
      p_token: TEST_REFRESHER_TOKEN,
      p_group: "К0109-23/1",
      p_from: "2026-05-04",
      p_to: "2026-05-31",
    });

    assert.equal(publishArgs.p_group, "К0109-23/1");
    assert.equal(publishArgs.p_weeks.length, 4);

    const expectedWeeks = ["2026-05-04", "2026-05-11", "2026-05-18", "2026-05-25"];
    const expectedOverrideDates = [["2026-05-05"], ["2026-05-14"], [], ["2026-05-31"]];

    for (let i = 0; i < 4; i++) {
      const signedWeek = publishArgs.p_weeks[i];
      const expectedWeekStart = expectedWeeks[i];
      assert.equal(signedWeek.week_start, expectedWeekStart);

      // 1. Payload structure & stripping of created_by / updated_at
      const parsed = JSON.parse(signedWeek.payload);
      assert.equal(parsed.v, 1);
      assert.equal(parsed.group, "К0109-23/1");
      assert.equal(parsed.weekStart, expectedWeekStart);
      assert.equal(parsed.fetchedAt, publishArgs.p_fetched_at);
      assert.deepEqual(parsed.data.events, eventsByWeek[expectedWeekStart]);
      assert.deepEqual(
        parsed.overrides.map((o) => o.date),
        expectedOverrideDates[i],
      );

      for (const override of parsed.overrides) {
        assert.equal("created_by" in override, false, "created_by MUST be stripped from signed payload");
        assert.equal("updated_at" in override, false, "updated_at MUST be stripped from signed payload");
      }
      assert.ok(!signedWeek.payload.includes("created_by"));
      assert.ok(!signedWeek.payload.includes("updated_at"));
      assert.ok(!signedWeek.payload.includes("curator-"));

      // 2. ECDSA P-256 / SHA-256 raw (r||s) signature verification
      const sigBytes = Buffer.from(signedWeek.signature, "base64");
      assert.equal(sigBytes.length, 64, "ECDSA P-256 raw r||s signature must be 64 bytes");

      const validSig = await crypto.subtle.verify(
        { name: "ECDSA", hash: "SHA-256" },
        keyPair.publicKey,
        sigBytes,
        Buffer.from(signedWeek.payload, "utf8"),
      );
      assert.equal(validSig, true, `signature verification failed for week ${expectedWeekStart}`);

      const tamperedPayload = signedWeek.payload.replace(`"v":1`, `"v":2`);
      const tamperedValid = await crypto.subtle.verify(
        { name: "ECDSA", hash: "SHA-256" },
        keyPair.publicKey,
        sigBytes,
        Buffer.from(tamperedPayload, "utf8"),
      );
      assert.equal(tamperedValid, false, "tampered payload must fail signature verification");

      // 3. Canonical key-sorted JSON SHA-256 events_hash
      const expectedHash = await sha256Hex(JSON.stringify(sortCanonical(eventsByWeek[expectedWeekStart])));
      assert.equal(signedWeek.events_hash, expectedHash);
    }

    // Key insertion order invariance check for week 0.
    const reorderedWeek0Events = {
      "2026-05-04": [{ flags: [{ a: false, b: true }], subject: "Algebra", time: "09:00" }],
      "2026-05-06": [{ meta: { a: 1, z: 2 }, subject: "Algorithms", room: "305" }],
    };
    const reorderedHash = await sha256Hex(JSON.stringify(sortCanonical(reorderedWeek0Events)));
    assert.equal(publishArgs.p_weeks[0].events_hash, reorderedHash);
  });

  it("HTML entity decoding: decodes &amp;quot; once to &quot; (no double-unescaping) and decodes numeric &#39; / &#x27;", async (t) => {
    useClock(t, "2026-05-14T10:00:00Z");

    const searchHtml = [
      '<div data-group="Group&amp;quot;Literal"></div>',
      '<div data-group="O&#39;Brien-1"></div>',
      '<div data-group="O&#x27;Neil-2"></div>',
      '<div data-group="O&#X27;Connor-3"></div>',
      '<div data-group="Tag&amp;lt;Safe&amp;gt;"></div>',
    ].join("");

    let currentMonday = "2026-05-11";
    const env = setupEnvAndFetch(
      t,
      { DRY_RUN: "placeholder" },
      async (url, init) => {
        if (url === "https://schedule.siriusuniversity.ru/") {
          return makeHttpResponse(makeLivewireInitialHtml());
        }
        if (url === "https://schedule.siriusuniversity.ru/livewire/message/main-grid") {
          const upd = JSON.parse(init.body).updates[0];
          if (upd.type === "syncInput") {
            return makeHttpResponse({
              effects: { html: searchHtml },
              serverMemo: { checksum: "chk-1", data: {} },
            });
          }
          if (upd.payload.method === "set") currentMonday = "2026-05-11";
          else if (upd.payload.method === "minusWeek") currentMonday = addDaysIso(currentMonday, -7);
          else if (upd.payload.method === "addWeek") currentMonday = addDaysIso(currentMonday, 7);
          return makeHttpResponse({
            effects: {},
            serverMemo: {
              checksum: "chk-2",
              data: { date: isoToSiteDate(currentMonday), events: {} },
            },
          });
        }
        throw new Error(`Unexpected URL: ${url}`);
      },
    );

    async function runDryExists(groupName) {
      env.setEnv("DRY_RUN", groupName);
      const res = await refreshScheduleHandler({});
      return JSON.parse(res.body);
    }

    // Named entities: &amp;quot; decodes ONCE to literal &quot; (does NOT double-unescape to ")
    assert.equal((await runDryExists("Group&quot;Literal")).exists, true);
    assert.equal((await runDryExists('Group"Literal')).exists, false);

    // Named entities: &amp;lt; / &amp;gt; also decode only once
    assert.equal((await runDryExists("Tag&lt;Safe&gt;")).exists, true);
    assert.equal((await runDryExists("Tag<Safe>")).exists, false);

    // Numeric decimal &#39; and hex &#x27; / &#X27; decode cleanly to apostrophe
    assert.equal((await runDryExists("O'Brien-1")).exists, true);
    assert.equal((await runDryExists("O'Neil-2")).exists, true);
    assert.equal((await runDryExists("O'Connor-3")).exists, true);
  });

  it("runaway week-walk DoS guard: fails group when site date is >104 weeks away without looping endlessly", async (t) => {
    useClock(t, "2026-05-14T10:00:00Z");
    const errLogs = captureConsoleError(t);
    const { privateJwkJson } = await generateSigningKeyPair();

    // first = 2026-05-04:
    // - 08.05.2028 is +105 weeks (steps = -105, |steps| > 104)
    // - 29.04.2024 is -105 weeks (steps = +105, |steps| > 104)
    // - "not-a-date" is malformed
    // - 14.05.2026 is healthy and must still publish in the same batch
    const dateByGroup = {
      "FAR-FUTURE-105W": "08.05.2028",
      "FAR-PAST-105W": "29.04.2024",
      "BAD-DATE-GROUP": "not-a-date",
      "HEALTHY-GROUP": "14.05.2026",
    };

    const methodsByGroup = new Map();
    const publishedGroups = [];
    let activeGroup = null;
    let currentMonday = "2026-05-11";

    setupEnvAndFetch(
      t,
      {
        DRY_RUN: undefined,
        SUPABASE_URL: TEST_SUPABASE_URL,
        SUPABASE_KEY: TEST_SUPABASE_KEY,
        REFRESHER_TOKEN: TEST_REFRESHER_TOKEN,
        SIGNING_KEY: privateJwkJson,
      },
      async (url, init) => {
        if (url === `${TEST_SUPABASE_URL}/rest/v1/rpc/refresher_stale_groups`) {
          return makeHttpResponse([
            { group_name: "FAR-FUTURE-105W", refreshed_at: "2026-05-14T08:00:00Z" },
            { group_name: "FAR-PAST-105W", refreshed_at: "2026-05-14T08:00:00Z" },
            { group_name: "BAD-DATE-GROUP", refreshed_at: "2026-05-14T08:00:00Z" },
            { group_name: "HEALTHY-GROUP", refreshed_at: "2026-05-14T08:00:00Z" },
          ]);
        }
        if (url === `${TEST_SUPABASE_URL}/rest/v1/rpc/refresher_overrides`) {
          return makeHttpResponse([]);
        }
        if (url === `${TEST_SUPABASE_URL}/rest/v1/rpc/refresher_publish`) {
          publishedGroups.push(JSON.parse(init.body).p_group);
          return makeHttpResponse("");
        }
        if (url === "https://schedule.siriusuniversity.ru/") {
          return makeHttpResponse(makeLivewireInitialHtml());
        }
        if (url === "https://schedule.siriusuniversity.ru/livewire/message/main-grid") {
          const upd = JSON.parse(init.body).updates[0];
          const { method, params } = upd.payload;

          if (method === "set") {
            activeGroup = params[0];
            methodsByGroup.set(activeGroup, ["set"]);
            if (activeGroup === "HEALTHY-GROUP") currentMonday = "2026-05-11";
            return makeHttpResponse({
              effects: {},
              serverMemo: {
                checksum: `chk-set-${activeGroup}`,
                data: { date: dateByGroup[activeGroup], events: {} },
              },
            });
          }

          methodsByGroup.get(activeGroup).push(method);
          if (method === "minusWeek") currentMonday = addDaysIso(currentMonday, -7);
          else if (method === "addWeek") currentMonday = addDaysIso(currentMonday, 7);

          return makeHttpResponse({
            effects: {},
            serverMemo: {
              checksum: `chk-${activeGroup}-${currentMonday}`,
              data: { date: isoToSiteDate(currentMonday), events: {} },
            },
          });
        }
        throw new Error(`Unexpected fetch URL: ${url}`);
      },
    );

    const res = await refreshScheduleHandler({});
    assert.equal(res.statusCode, 200);
    assert.deepEqual(JSON.parse(res.body), {
      refreshed: ["HEALTHY-GROUP"],
      dropped: [],
      failed: ["FAR-FUTURE-105W", "FAR-PAST-105W", "BAD-DATE-GROUP"],
    });

    // Guarded groups must NEVER invoke addWeek / minusWeek!
    assert.deepEqual(methodsByGroup.get("FAR-FUTURE-105W"), ["set"]);
    assert.deepEqual(methodsByGroup.get("FAR-PAST-105W"), ["set"]);
    assert.deepEqual(methodsByGroup.get("BAD-DATE-GROUP"), ["set"]);

    // Healthy group in the same batch still walked and published cleanly.
    assert.deepEqual(methodsByGroup.get("HEALTHY-GROUP"), ["set", "minusWeek", "addWeek", "addWeek", "addWeek"]);
    assert.deepEqual(publishedGroups, ["HEALTHY-GROUP"]);
    assert.equal(errLogs.length, 3);
  });

  it("[empirical characterization] decodeEntities decodes in one pass: &amp;#39; stays &#39; (refresh-schedule/index.js)", async (t) => {
    useClock(t, "2026-05-14T10:00:00Z");

    const searchHtml = '<div data-group="Double&amp;#39;Dec"></div><div data-group="Double&amp;#x27;Hex"></div>';
    let currentMonday = "2026-05-11";
    const env = setupEnvAndFetch(
      t,
      { DRY_RUN: "placeholder" },
      async (url, init) => {
        if (url === "https://schedule.siriusuniversity.ru/") {
          return makeHttpResponse(makeLivewireInitialHtml());
        }
        if (url === "https://schedule.siriusuniversity.ru/livewire/message/main-grid") {
          const upd = JSON.parse(init.body).updates[0];
          if (upd.type === "syncInput") {
            return makeHttpResponse({
              effects: { html: searchHtml },
              serverMemo: { checksum: "chk-1", data: {} },
            });
          }
          if (upd.payload.method === "set") currentMonday = "2026-05-11";
          else if (upd.payload.method === "minusWeek") currentMonday = addDaysIso(currentMonday, -7);
          else if (upd.payload.method === "addWeek") currentMonday = addDaysIso(currentMonday, 7);
          return makeHttpResponse({
            effects: {},
            serverMemo: { checksum: "chk-2", data: { date: isoToSiteDate(currentMonday), events: {} } },
          });
        }
        throw new Error(`Unexpected URL: ${url}`);
      },
    );

    // Fixed: one pass, &amp;#39; -> &#39; (not ').
    env.setEnv("DRY_RUN", "Double'Dec");
    assert.equal(JSON.parse((await refreshScheduleHandler({})).body).exists, false);

    env.setEnv("DRY_RUN", "Double&#39;Dec");
    assert.equal(JSON.parse((await refreshScheduleHandler({})).body).exists, true);

    env.setEnv("DRY_RUN", "Double'Hex");
    assert.equal(JSON.parse((await refreshScheduleHandler({})).body).exists, false);

    env.setEnv("DRY_RUN", "Double&#x27;Hex");
    assert.equal(JSON.parse((await refreshScheduleHandler({})).body).exists, true);
  });

  it("[empirical characterization] decodeEntities drops an out-of-range numeric entity instead of throwing RangeError (refresh-schedule/index.js)", async (t) => {
    useClock(t, "2026-05-14T10:00:00Z");
    const errLogs = captureConsoleError(t);
    const { privateJwkJson } = await generateSigningKeyPair();

    const env = setupEnvAndFetch(t, {
      DRY_RUN: undefined,
      SUPABASE_URL: TEST_SUPABASE_URL,
      SUPABASE_KEY: TEST_SUPABASE_KEY,
      REFRESHER_TOKEN: TEST_REFRESHER_TOKEN,
      SIGNING_KEY: privateJwkJson,
    });

    // Case A: out-of-range codepoint in exists() search HTML fails the group cleanly via try/catch.
    env.setFetch(async (url) => {
      if (url === `${TEST_SUPABASE_URL}/rest/v1/rpc/refresher_stale_groups`) {
        return makeHttpResponse([{ group_name: "TEST-CP", refreshed_at: null }]);
      }
      if (url === "https://schedule.siriusuniversity.ru/") {
        return makeHttpResponse(makeLivewireInitialHtml());
      }
      if (url === "https://schedule.siriusuniversity.ru/livewire/message/main-grid") {
        return makeHttpResponse({
          effects: { html: '<div data-group="Bad&#99999999;CodePoint"></div>' },
          serverMemo: { checksum: "chk-1", data: {} },
        });
      }
      throw new Error(`Unexpected URL: ${url}`);
    });

    await refreshScheduleHandler({});
    assert.ok(!errLogs.some((e) => e.some((x) => x instanceof RangeError)));

    // Case B: out-of-range codepoint in wire:initial-data rejects the entire handler invocation.
    env.setEnv("DRY_RUN", "TEST-CP");
    env.setFetch(async () =>
      makeHttpResponse(
        `<html><script>window.livewire_token = 'tok';</script><div wire:initial-data="{&quot;x&quot;:&quot;&#x110000;&quot;}"></div></html>`,
      ),
    );
    await refreshScheduleHandler({}).catch((e) => assert.ok(!(e instanceof RangeError)));
  });

  it("[empirical characterization] Livewire.update() refuses a component name that would leave the endpoint (refresh-schedule/index.js)", async (t) => {
    useClock(t, "2026-05-14T10:00:00Z");

    const requestedUrls = [];
    setupEnvAndFetch(
      t,
      { DRY_RUN: "К0109-23/1" },
      async (url) => {
        requestedUrls.push(url);
        if (url === "https://schedule.siriusuniversity.ru/") {
          return makeHttpResponse(
            makeLivewireInitialHtml({
              fingerprint: { id: "fp-1", name: "../../admin/injected", locale: "ru" },
            }),
          );
        }
        return makeHttpResponse({
          effects: { html: "" },
          serverMemo: { checksum: "chk-1", data: {} },
        });
      },
    );

    await assert.rejects(() => refreshScheduleHandler({}), /bad component name/);
    assert.deepEqual(requestedUrls, ["https://schedule.siriusuniversity.ru/"]);
  });

  it("the long-lived remember-me cookie is never forwarded to LKS (navi-access/index.js)", async (t) => {
    const sentCookies = [];
    setupEnvAndFetch(t, { NAVI_URL: TEST_NAVI_URL, NAVI_KEY: TEST_NAVI_KEY }, async (url, init) => {
      sentCookies.push(init.headers.Cookie);
      return makeNaviResponse();
    });

    const ok = await naviAccessHandler({
      httpMethod: "POST",
      body: JSON.stringify({ lks: "XSRF-TOKEN=x; remember_web_abc=r; laravel_session=s" }),
    });
    assert.equal(ok.statusCode, 200);
    const onlyRemember = await naviAccessHandler({ httpMethod: "POST", body: JSON.stringify({ lks: "remember_web_abc=r" }) });
    assert.equal(onlyRemember.statusCode, 400);
    assert.deepEqual(sentCookies, ["XSRF-TOKEN=x; laravel_session=s"]);
  });
});
