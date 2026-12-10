import assert from "node:assert/strict";
import { test } from "node:test";
import { canonical, clientIp, Invalid, readBounded, Refused, submit } from "./submit.ts";

type DbRow = Record<string, unknown>;

type RecordedRequest = {
  rawUrl: string;
  url: URL;
  table: string;
  method: string;
  headers: Record<string, string>;
  body: unknown;
};

const EXPECTED_OVERRIDE_COLUMNS = [
  "id",
  "group_name",
  "date",
  "start_time",
  "action",
  "new_start_time",
  "end_time",
  "discipline",
  "type",
  "classroom",
  "teachers",
  "comment",
  "online_url",
] as const;

function currentMondayUtc(): string {
  const monday = new Date();
  monday.setUTCDate(monday.getUTCDate() - ((monday.getUTCDay() + 6) % 7));
  return monday.toISOString().slice(0, 10);
}

function addDays(iso: string, days: number): string {
  const date = new Date(iso + "T00:00:00Z");
  date.setUTCDate(date.getUTCDate() + days);
  return date.toISOString().slice(0, 10);
}

async function sha256Hex(text: string): Promise<string> {
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text)));
  return [...digest].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function streamFromChunks(
  chunks: Uint8Array[],
  hooks?: { onPull?: (index: number) => void; onCancel?: () => void; highWaterMark?: number },
): ReadableStream<Uint8Array> {
  let idx = 0;
  return new ReadableStream<Uint8Array>(
    {
      pull(controller) {
        hooks?.onPull?.(idx);
        if (idx >= chunks.length) {
          controller.close();
          return;
        }
        controller.enqueue(chunks[idx++]);
      },
      cancel() {
        hooks?.onCancel?.();
      },
    },
    { highWaterMark: hooks?.highWaterMark ?? 0 },
  );
}

function createMockDb(options?: {
  groupName?: string;
  refreshedAt?: string | null;
  overrides?: DbRow[];
  onAfterRequest?: (req: RecordedRequest, state: { groups: DbRow[]; snapshots: DbRow[] }) => void;
}) {
  const groupName = options?.groupName ?? "test-group";
  const groups: DbRow[] = [{ group_name: groupName, refreshed_at: options?.refreshedAt ?? null }];
  const snapshots: DbRow[] = [];
  const overrides: DbRow[] = options?.overrides ? options.overrides.map((o) => ({ ...o })) : [];
  const requests: RecordedRequest[] = [];
  const weekStart = currentMondayUtc();
  const defaultWeeks = [{ weekStart, events: [{ discipline: "Math", start: "09:00" }] }];

  function issueLease(
    install: string,
    weeks: { weekStart: string; events: unknown }[] = defaultWeeks,
    group = groupName,
  ) {
    const lease = crypto.randomUUID();
    const target = groups.find((g) => g.group_name === group) ?? groups[0];
    Object.assign(target, {
      lease_token: lease,
      lease_install: install,
      lease_until: new Date(Date.now() + 90_000).toISOString(),
    });
    return { group, lease, install, weeks };
  }

  function projectColumns(row: DbRow, selectParam: string | null): DbRow {
    if (!selectParam || selectParam === "*") return { ...row };
    const projected: DbRow = {};
    for (const col of selectParam.split(",").map((c) => c.trim()).filter(Boolean)) {
      if (Object.hasOwn(row, col)) projected[col] = row[col];
    }
    return projected;
  }

  const fakeFetch: typeof fetch = async (input, init) => {
    const rawUrl = String(input);
    const url = new URL(rawUrl);
    assert.equal(url.origin, "https://database.invalid");
    const table = url.pathname.replace("/rest/v1/", "");
    const method = init?.method ?? "GET";
    const body = init?.body === undefined ? undefined : JSON.parse(String(init.body));
    const headers: Record<string, string> = {};
    if (init?.headers) {
      for (const [k, v] of new Headers(init.headers).entries()) headers[k] = v;
    }

    const record: RecordedRequest = { rawUrl, url, table, method, headers, body };
    requests.push(record);

    const matches = (row: DbRow) =>
      [...url.searchParams].every(([key, filter]) => {
        if (["select", "order", "on_conflict"].includes(key)) return true;
        const dot = filter.indexOf(".");
        const op = filter.slice(0, dot);
        const value = filter.slice(dot + 1);
        const cell = row[key];
        if (op === "eq") return cell === value;
        if (op === "is" && value === "null") return cell == null;
        if (op === "gte") return typeof cell === "string" && cell >= value;
        if (op === "lte") return typeof cell === "string" && cell <= value;
        assert.fail(`Unexpected filter on ${key}: ${filter}`);
      });

    let response: Response;
    if (table === "tracked_groups" && method === "PATCH") {
      const matched = groups.filter(matches);
      matched.forEach((row) => Object.assign(row, body));
      const selectParam = url.searchParams.get("select");
      response = Response.json(matched.map((r) => projectColumns(r, selectParam)));
    } else if (table === "schedule_snapshots") {
      if (method === "GET") {
        const selectParam = url.searchParams.get("select");
        response = Response.json(snapshots.filter(matches).map((r) => projectColumns(r, selectParam)));
      } else if (method === "POST") {
        const existing = snapshots.find(
          (row) => row.group_name === body.group_name && row.week_start === body.week_start,
        );
        if (existing) {
          if (url.searchParams.get("on_conflict") !== "group_name,week_start") {
            response = new Response("duplicate key value violates unique constraint", { status: 409 });
          } else {
            Object.assign(existing, body);
            response = new Response(null, { status: 204 });
          }
        } else {
          snapshots.push({ ...body });
          response = new Response(null, { status: 204 });
        }
      } else if (method === "PATCH") {
        snapshots.filter(matches).forEach((row) => Object.assign(row, body));
        response = new Response(null, { status: 204 });
      } else {
        assert.fail(`Unexpected method on schedule_snapshots: ${method}`);
      }
    } else if (table === "schedule_overrides" && method === "GET") {
      const selectParam = url.searchParams.get("select");
      const matched = overrides.filter(matches);
      response = Response.json(matched.map((r) => projectColumns(r, selectParam)));
    } else {
      assert.fail(`Unexpected request: ${method} ${table}`);
    }

    options?.onAfterRequest?.(record, { groups, snapshots });
    return response;
  };

  return { groups, snapshots, overrides, requests, weekStart, defaultWeeks, issueLease, fakeFetch };
}

test("readBounded DoS & streaming defenses", async (t) => {
  await t.test("declared Content-Length > max returns null immediately without reading stream", async () => {
    const max = 100;
    let pullCount = 0;
    const stream = streamFromChunks([new Uint8Array(50)], {
      onPull: () => {
        pullCount++;
      },
    });
    const req = new Request("https://example.invalid/submit", {
      method: "POST",
      headers: { "content-length": String(max + 1) },
      body: stream,
      duplex: "half",
    } as RequestInit);

    const result = await readBounded(req, max);
    assert.equal(result, null);
    assert.equal(pullCount, 0, "stream must not be pulled when Content-Length exceeds max");
    assert.equal(req.bodyUsed, false, "request body must remain unread");
  });

  await t.test("lying Content-Length: 10 with chunked stream totaling max + 1 aborts mid-stream and returns null", async () => {
    const max = 100;
    let pulled = 0;
    let cancelled = false;
    // First 3 chunks sum to 40 + 40 + 21 = 101 (max + 1); remaining 5 chunks must never be drained.
    const chunks = [
      new Uint8Array(40).fill(0x61),
      new Uint8Array(40).fill(0x62),
      new Uint8Array(21).fill(0x63),
      new Uint8Array(40).fill(0x64),
      new Uint8Array(40).fill(0x65),
      new Uint8Array(40).fill(0x66),
      new Uint8Array(40).fill(0x67),
      new Uint8Array(40).fill(0x68),
    ];
    const stream = streamFromChunks(chunks, {
      onPull: () => {
        pulled++;
      },
      onCancel: () => {
        cancelled = true;
      },
      highWaterMark: 0,
    });
    const req = new Request("https://example.invalid/submit", {
      method: "POST",
      headers: { "content-length": "10" },
      body: stream,
      duplex: "half",
    } as RequestInit);

    const result = await readBounded(req, max);
    assert.equal(result, null);
    assert.ok(pulled <= 4, `expected mid-stream abort, but pulled ${pulled} of ${chunks.length} chunks`);
    assert.ok(pulled < chunks.length, "must stop reading before draining the entire stream");
    assert.equal(cancelled, true, "underlying stream should be cancelled on early return");
  });

  await t.test("missing or non-numeric Content-Length still enforces byte limit on streamed body", async () => {
    const max = 64;
    const stream = streamFromChunks([new Uint8Array(32).fill(0x78), new Uint8Array(33).fill(0x79)]);
    const req = new Request("https://example.invalid/submit", {
      method: "POST",
      body: stream,
      duplex: "half",
    } as RequestInit);
    assert.equal(await readBounded(req, max), null);

    const nanStream = streamFromChunks([new Uint8Array(65).fill(0x7a)]);
    const nanReq = new Request("https://example.invalid/submit", {
      method: "POST",
      headers: { "content-length": "not-a-number" },
      body: nanStream,
      duplex: "half",
    } as RequestInit);
    assert.equal(await readBounded(nanReq, max), null);
  });

  await t.test("exact max bytes succeeds and multi-byte UTF-8 Cyrillic split across chunks decodes identically", async () => {
    // Exact ASCII max bytes
    const ascii = "a".repeat(128);
    const asciiBytes = new TextEncoder().encode(ascii);
    const asciiReq = new Request("https://example.invalid/submit", {
      method: "POST",
      headers: { "content-length": String(asciiBytes.length) },
      body: streamFromChunks([asciiBytes.subarray(0, 64), asciiBytes.subarray(64)]),
      duplex: "half",
    } as RequestInit);
    assert.equal(await readBounded(asciiReq, asciiBytes.length), ascii);

    // Multi-byte UTF-8 Cyrillic + em-dash + 4-byte emoji, split 1 byte per chunk across every char boundary
    const cyrillic = "Понедельник: Математический анализ — Ауд. 305 (Иванов И.И.) 🎓";
    const utf8 = new TextEncoder().encode(cyrillic);
    assert.ok(utf8.length > cyrillic.length, "UTF-8 byte length must exceed UTF-16 length");

    const oneByteChunks = Array.from(utf8, (b) => new Uint8Array([b]));
    const splitReq = new Request("https://example.invalid/submit", {
      method: "POST",
      body: streamFromChunks(oneByteChunks),
      duplex: "half",
    } as RequestInit);
    assert.equal(await readBounded(splitReq, utf8.length), cyrillic);

    // Byte count (not JS string length) governs the bound: utf8.length - 1 must reject
    const overByOneByteReq = new Request("https://example.invalid/submit", {
      method: "POST",
      body: streamFromChunks(oneByteChunks),
      duplex: "half",
    } as RequestInit);
    assert.equal(await readBounded(overByOneByteReq, utf8.length - 1), null);
  });

  await t.test("empty body returns empty string", async () => {
    const req = new Request("https://example.invalid/submit", { method: "POST" });
    assert.equal(await readBounded(req, 100), "");
  });
});

test("clientIp anti-spoofing", () => {
  assert.equal(
    clientIp(new Headers({ "cf-connecting-ip": " 203.0.113.9 ", "x-forwarded-for": "198.51.100.1, 10.0.0.1" })),
    "203.0.113.9",
  );
  assert.equal(
    clientIp(new Headers({ "cf-connecting-ip": "2001:db8::42", "x-forwarded-for": "spoofed.client, 192.0.2.5" })),
    "2001:db8::42",
  );
  assert.equal(
    clientIp(new Headers({ "x-forwarded-for": "127.0.0.1, 10.0.0.1,  198.51.100.77 \t" })),
    "198.51.100.77",
  );
  assert.equal(
    clientIp(new Headers({ "x-forwarded-for": "192.0.2.1, 2001:db8::99 " })),
    "2001:db8::99",
  );
  assert.equal(clientIp(new Headers({ "x-forwarded-for": "  198.51.100.5  " })), "198.51.100.5");
  assert.equal(clientIp(new Headers()), "");
  assert.equal(clientIp(new Headers({ "x-forwarded-for": "" })), "");
  assert.equal(clientIp(new Headers({ "x-forwarded-for": "   " })), "");
  assert.equal(clientIp(new Headers({ "x-forwarded-for": "198.51.100.1,   " })), "");
  const appended = new Headers();
  appended.append("x-forwarded-for", "spoofed-client");
  appended.append("x-forwarded-for", "203.0.113.55");
  assert.equal(clientIp(appended), "203.0.113.55");
});

test("canonical normalization & hardening", async (t) => {
  await t.test("nested objects with reversed keys produce identical canonical JSON and SHA-256 hashes", async () => {
    const a = {
      z: 1,
      m: { beta: true, alpha: { d: "4", c: 3, a: null } },
      a: [{ y: 2, x: 1 }, { b: "two", a: "one" }],
    };
    const b = {
      a: [{ x: 1, y: 2 }, { a: "one", b: "two" }],
      m: { alpha: { a: null, c: 3, d: "4" }, beta: true },
      z: 1,
    };

    const jsonA = JSON.stringify(canonical(a));
    const jsonB = JSON.stringify(canonical(b));
    assert.equal(jsonA, jsonB);
    assert.equal(
      jsonA,
      '{"a":[{"x":1,"y":2},{"a":"one","b":"two"}],"m":{"alpha":{"a":null,"c":3,"d":"4"},"beta":true},"z":1}',
    );
    assert.equal(await sha256Hex(jsonA), await sha256Hex(jsonB));
  });

  await t.test("arrays preserve element order while canonicalizing nested object elements", () => {
    const first = [
      { start: "09:00", discipline: "Math", meta: { room: "305", building: "A" } },
      { start: "11:00", discipline: "Physics", meta: { room: "102", building: "B" } },
    ];
    const reorderedKeys = [
      { meta: { building: "A", room: "305" }, discipline: "Math", start: "09:00" },
      { meta: { building: "B", room: "102" }, discipline: "Physics", start: "11:00" },
    ];
    const swappedOrder = [reorderedKeys[1], reorderedKeys[0]];

    assert.equal(JSON.stringify(canonical(first)), JSON.stringify(canonical(reorderedKeys)));
    assert.notEqual(JSON.stringify(canonical(first)), JSON.stringify(canonical(swappedOrder)));
    assert.equal(JSON.stringify(canonical([3, 1, 2])), "[3,1,2]");
  });

  await t.test("prototype pollution safety preserves __proto__ as own key without polluting Object.prototype", () => {
    const input = JSON.parse('{"__proto__":{"polluted":true},"a":1}');
    const out = canonical(input);

    assert.equal(Object.getOwnPropertyDescriptor(Object.prototype, "polluted"), undefined);
    assert.equal("polluted" in ({} as Record<string, unknown>), false);
    assert.equal(typeof out, "object");
    assert.notEqual(out, null);
    assert.equal(Object.hasOwn(out as object, "__proto__"), true);
    assert.notEqual(Object.getPrototypeOf(out), (out as Record<string, unknown>)["__proto__"]);
    assert.equal(JSON.stringify(out), '{"__proto__":{"polluted":true},"a":1}');

    const nested = JSON.parse('{"a":1,"__proto__":{"z":2,"polluted":true,"b":1}}');
    const nestedOut = canonical(nested);
    assert.equal(Object.getOwnPropertyDescriptor(Object.prototype, "polluted"), undefined);
    assert.equal(Object.hasOwn(nestedOut as object, "__proto__"), true);
    assert.equal(JSON.stringify(nestedOut), '{"__proto__":{"b":1,"polluted":true,"z":2},"a":1}');
  });

  await t.test("canonical() caps nesting at 32 levels and refuses deeper input with Invalid", () => {
    // EMPIRICAL FINDING (v1.15.2 untouched engine): submit.ts:121-127 canonical() performs unbounded recursion
    // without a depth limit — 100-level nesting succeeds and extreme nesting overflows the JS stack with RangeError.
    let deepObj: Record<string, unknown> = { leaf: 1 };
    for (let i = 0; i < 30; i++) deepObj = { n: deepObj };

    let deepArr: unknown = 1;
    for (let i = 0; i < 30; i++) deepArr = [deepArr];

    let deepMixed: unknown = { leaf: "ok" };
    for (let i = 0; i < 30; i++) deepMixed = i % 2 === 0 ? [deepMixed] : { k: deepMixed };

    assert.equal(JSON.stringify(canonical(deepObj)), JSON.stringify(deepObj));
    assert.equal(JSON.stringify(canonical(deepArr)), JSON.stringify(deepArr));
    assert.equal(JSON.stringify(canonical(deepMixed)), JSON.stringify(deepMixed));

    let stackOverflowArr: unknown = 1;
    for (let i = 0; i < 20_000; i++) stackOverflowArr = [stackOverflowArr];
    assert.throws(() => canonical(stackOverflowArr), Invalid);

    // Realistic schedule nesting remains accepted
    const normal = { events: [{ teachers: [{ name: "Ivanov", meta: { dept: "CS" } }] }] };
    assert.equal(
      JSON.stringify(canonical(normal)),
      '{"events":[{"teachers":[{"meta":{"dept":"CS"},"name":"Ivanov"}]}]}',
    );
  });
});

test("submit input validation, injection & race/Sybil defenses", async (t) => {
  const pair = await crypto.subtle.generateKey({ name: "ECDSA", namedCurve: "P-256" }, true, ["sign", "verify"]);
  const env: Record<string, string> = {
    SUPABASE_URL: "https://database.invalid",
    SERVICE_KEY: "test-service-key",
    SIGNING_KEY: JSON.stringify(await crypto.subtle.exportKey("jwk", pair.privateKey)),
  };
  const runtime = globalThis as unknown as { Deno?: { env: { get(name: string): string | undefined } } };
  if (!runtime.Deno) {
    runtime.Deno = { env: { get: (name) => env[name] } };
    t.after(() => {
      delete runtime.Deno;
    });
  } else {
    t.mock.method(runtime.Deno.env, "get", (name: string) => env[name]);
  }

  await t.test("rejects non-string fields, non-UUID/injected lease, empty/oversized weeks, and non-object events with Invalid before fetch", async (t) => {
    let fetchCalls = 0;
    t.mock.method(globalThis, "fetch", async () => {
      fetchCalls++;
      return new Response(null, { status: 500 });
    });

    const validLease = crypto.randomUUID();
    const monday = currentMondayUtc();
    const validWeeks = [{ weekStart: monday, events: [{ discipline: "Math" }] }];
    const sevenDistinctWeeks = [-21, -14, -7, 0, 7, 14, 21].map((offset) => ({
      weekStart: addDays(monday, offset),
      events: [],
    }));

    const invalidPayloads: unknown[] = [
      // Non-string group / lease / install
      { group: 123, lease: validLease, install: "a", weeks: validWeeks },
      { group: null, lease: validLease, install: "a", weeks: validWeeks },
      { group: ["test-group"], lease: validLease, install: "a", weeks: validWeeks },
      { group: "test-group", lease: undefined, install: "a", weeks: validWeeks },
      { group: "test-group", lease: 42, install: "a", weeks: validWeeks },
      { group: "test-group", lease: validLease, install: null, weeks: validWeeks },
      { group: "test-group", lease: validLease, install: { id: "a" }, weeks: validWeeks },
      // Non-UUID lease including PostgREST parameter injection
      { group: "test-group", lease: "", install: "a", weeks: validWeeks },
      { group: "test-group", lease: "not-a-uuid", install: "a", weeks: validWeeks },
      {
        group: "test-group",
        lease: "00000000-0000-0000-0000-000000000000&group_name=neq.x",
        install: "a",
        weeks: validWeeks,
      },
      {
        group: "test-group",
        lease: "00000000-0000-0000-0000-000000000000\n",
        install: "a",
        weeks: validWeeks,
      },
      {
        group: "test-group",
        lease: "00000000-0000-0000-0000-00000000000g",
        install: "a",
        weeks: validWeeks,
      },
      // Empty / non-array / > MAX_WEEKS (7) weeks
      { group: "test-group", lease: validLease, install: "a", weeks: [] },
      { group: "test-group", lease: validLease, install: "a", weeks: null },
      { group: "test-group", lease: validLease, install: "a", weeks: "2026-01-05" },
      { group: "test-group", lease: validLease, install: "a", weeks: sevenDistinctWeeks },
      // Invalid events (null, primitives, undefined)
      { group: "test-group", lease: validLease, install: "a", weeks: [{ weekStart: monday, events: null }] },
      { group: "test-group", lease: validLease, install: "a", weeks: [{ weekStart: monday, events: "str" }] },
      { group: "test-group", lease: validLease, install: "a", weeks: [{ weekStart: monday, events: 123 }] },
      { group: "test-group", lease: validLease, install: "a", weeks: [{ weekStart: monday, events: true }] },
      { group: "test-group", lease: validLease, install: "a", weeks: [{ weekStart: monday, events: undefined }] },
      { group: "test-group", lease: validLease, install: "a", weeks: [null] },
    ];

    for (const payload of invalidPayloads) {
      await assert.rejects(
        submit(payload as Parameters<typeof submit>[0], "1.1.1.1"),
        Invalid,
        `expected Invalid for payload: ${JSON.stringify(payload)}`,
      );
    }
    assert.equal(fetchCalls, 0, "invalid payloads must reject before touching the database");
  });

  await t.test("rejects non-Monday weekStart (Tuesday..Sunday) and dates > 70 days past/future with Invalid", async (t) => {
    let fetchCalls = 0;
    t.mock.method(globalThis, "fetch", async () => {
      fetchCalls++;
      return new Response(null, { status: 500 });
    });

    const lease = crypto.randomUUID();
    const monday = currentMondayUtc();

    // Tuesday (+1) through Sunday (+6)
    for (let offset = 1; offset <= 6; offset++) {
      const badDate = addDays(monday, offset);
      await assert.rejects(
        submit({ group: "test-group", lease, install: "a", weeks: [{ weekStart: badDate, events: [] }] }, "1.1.1.1"),
        Invalid,
        `non-Monday offset +${offset} (${badDate}) must reject with Invalid`,
      );
    }

    // Valid Mondays strictly > 70 days in past (-77 = 11 weeks) and future (+84 = 12 weeks)
    for (const outOfRange of [addDays(monday, -77), addDays(monday, 84), addDays(monday, -364), addDays(monday, 364)]) {
      await assert.rejects(
        submit({ group: "test-group", lease, install: "a", weeks: [{ weekStart: outOfRange, events: [] }] }, "1.1.1.1"),
        Invalid,
        `out-of-range Monday (${outOfRange}) must reject with Invalid`,
      );
    }

    // Malformed ISO strings
    for (const malformed of ["2026-1-05", "not-a-date", "2026-01-05T00:00:00Z", ""]) {
      await assert.rejects(
        submit({ group: "test-group", lease, install: "a", weeks: [{ weekStart: malformed, events: [] }] }, "1.1.1.1"),
        Invalid,
        `malformed weekStart (${malformed}) must reject with Invalid`,
      );
    }

    assert.equal(fetchCalls, 0);
  });

  await t.test("impossible calendar dates are refused with Invalid (400), not a 500", async (t) => {
    // EMPIRICAL FINDING (v1.15.2 untouched engine): submit.ts:56,149-153 mondayOf() constructs new Date(iso + "T00:00:00Z")
    // without checking Number.isNaN(date.getTime()); Invalid Date throws RangeError at date.toISOString() (submit.ts:152)
    // instead of Invalid, whereas rollover dates ("2026-02-30", "2026-02-29") shift to a different ISO string and throw Invalid.
    let fetchCalls = 0;
    t.mock.method(globalThis, "fetch", async () => {
      fetchCalls++;
      return new Response(null, { status: 500 });
    });

    const lease = crypto.randomUUID();
    for (const invalidDate of ["2026-02-99", "2026-13-01", "2026-00-01", "2026-01-32"]) {
      await assert.rejects(
        submit({ group: "test-group", lease, install: "a", weeks: [{ weekStart: invalidDate, events: [] }] }, "1.1.1.1"),
        Invalid,
        `expected Invalid for "${invalidDate}"`,
      );
    }

    for (const rolloverDate of ["2026-02-30", "2026-02-29"]) {
      await assert.rejects(
        submit({ group: "test-group", lease, install: "a", weeks: [{ weekStart: rolloverDate, events: [] }] }, "1.1.1.1"),
        Invalid,
        `expected Invalid for rollover date "${rolloverDate}"`,
      );
    }
    assert.equal(fetchCalls, 0);
  });

  await t.test("duplicate weekStart entries are refused before the lease is used up", async (t) => {
    // EMPIRICAL FINDING (v1.15.2 untouched engine): submit.ts:55-60 does not deduplicate weekStart entries;
    // submit.ts:64-68 consumes the lease token, then submit.ts:104 executes two POST schedule_snapshots inserts
    // against stale pre-loop `existing`, failing on the second insert with HTTP 409 (unique constraint) without
    // reaching the final tracked_groups cleanup PATCH at submit.ts:114.
    const db = createMockDb();
    t.mock.method(globalThis, "fetch", db.fakeFetch);

    const dupWeeks = [
      { weekStart: db.weekStart, events: [{ discipline: "Math", start: "09:00" }] },
      { weekStart: db.weekStart, events: [{ discipline: "Physics", start: "11:00" }] },
    ];
    const req = db.issueLease("a", dupWeeks);

    await assert.rejects(submit(req, "1.1.1.1"), Invalid);
    assert.notEqual(db.groups[0].lease_token, null, "lease stays usable");
    assert.equal(db.snapshots.length, 0);
  });

  await t.test("PostgREST query parameter injection in group and install is strictly percent-encoded", async (t) => {
    const injectedGroup = "g&lease_token=not.is.null";
    const injectedInstall = "a&refreshed_at=is.null";

    // First verify that when only a benign group "g" exists, the injected group name does not match it.
    const benignDb = createMockDb({ groupName: "g" });
    t.mock.method(globalThis, "fetch", benignDb.fakeFetch);
    benignDb.issueLease("a");
    await assert.rejects(
      submit(
        { group: injectedGroup, lease: crypto.randomUUID(), install: injectedInstall, weeks: benignDb.defaultWeeks },
        "1.1.1.1",
      ),
      Refused,
    );
    assert.equal(benignDb.requests.length, 1);
    const probeQuery = benignDb.requests[0].rawUrl.split("?")[1] ?? "";
    assert.ok(probeQuery.includes("group_name=eq.g%26lease_token%3Dnot.is.null"), `raw query: ${probeQuery}`);
    assert.ok(probeQuery.includes("lease_install=eq.a%26refreshed_at%3Dis.null"), `raw query: ${probeQuery}`);
    assert.equal(benignDb.requests[0].url.searchParams.has("refreshed_at"), false);
    assert.equal(benignDb.requests[0].url.searchParams.getAll("lease_token").length, 1);

    // Now exercise every outbound query path (claim PATCH, snapshots GET, overrides GET, snapshot POST/PATCH, release PATCH).
    const db = createMockDb({ groupName: injectedGroup });
    t.mock.method(globalThis, "fetch", db.fakeFetch);
    assert.deepEqual(await submit(db.issueLease(injectedInstall), "1.1.1.1"), { published: 0, pending: 1 });
    // Second submit with same install updates existing pending snapshot via PATCH schedule_snapshots?group_name=eq...
    assert.deepEqual(await submit(db.issueLease(injectedInstall), "1.1.1.1"), { published: 0, pending: 1 });

    assert.ok(db.requests.length >= 8, "expected full set of outbound REST requests");
    for (const r of db.requests) {
      const rawQuery = r.rawUrl.split("?")[1] ?? "";
      assert.equal(
        rawQuery.includes("&lease_token=not.is.null"),
        false,
        `unencoded lease_token injection leaked into ${r.rawUrl}`,
      );
      assert.equal(
        rawQuery.includes("&refreshed_at=is.null"),
        false,
        `unencoded refreshed_at injection leaked into ${r.rawUrl}`,
      );
      assert.equal(r.url.searchParams.has("refreshed_at"), false, `injected param parsed in ${r.rawUrl}`);
      if (r.url.searchParams.has("group_name")) {
        assert.equal(r.url.searchParams.get("group_name"), `eq.${injectedGroup}`);
        assert.ok(
          rawQuery.includes("group_name=eq.g%26lease_token%3Dnot.is.null"),
          `group_name not percent-encoded in ${r.rawUrl}`,
        );
      }
      if (r.url.searchParams.has("lease_install")) {
        assert.equal(r.url.searchParams.get("lease_install"), `eq.${injectedInstall}`);
        assert.ok(
          rawQuery.includes("lease_install=eq.a%26refreshed_at%3Dis.null"),
          `lease_install not percent-encoded in ${r.rawUrl}`,
        );
      }
    }
  });

  await t.test("empty ip on phone A or phone B never confirms a changed week", async (t) => {
    // Case 1: Phone A has empty IP, Phone B has real IP
    const db1 = createMockDb();
    t.mock.method(globalThis, "fetch", db1.fakeFetch);
    assert.deepEqual(await submit(db1.issueLease("a"), ""), { published: 0, pending: 1 });
    assert.equal(db1.snapshots[0].pending_ip, null);
    assert.deepEqual(await submit(db1.issueLease("b"), "2.2.2.2"), { published: 0, pending: 1 });
    assert.equal(db1.snapshots[0].payload, undefined);
    assert.equal(db1.snapshots[0].signature, undefined);
    assert.equal(db1.snapshots[0].pending_install, "b");
    assert.equal(db1.snapshots[0].pending_ip, "2.2.2.2");

    // Case 2: Phone A has real IP, Phone B has empty IP
    const db2 = createMockDb();
    t.mock.method(globalThis, "fetch", db2.fakeFetch);
    assert.deepEqual(await submit(db2.issueLease("a"), "1.1.1.1"), { published: 0, pending: 1 });
    assert.deepEqual(await submit(db2.issueLease("b"), ""), { published: 0, pending: 1 });
    assert.equal(db2.snapshots[0].payload, undefined);
    assert.equal(db2.snapshots[0].signature, undefined);
    assert.equal(db2.snapshots[0].pending_ip, null);

    // Case 3: Both phones have empty IP
    const db3 = createMockDb();
    t.mock.method(globalThis, "fetch", db3.fakeFetch);
    assert.deepEqual(await submit(db3.issueLease("a"), ""), { published: 0, pending: 1 });
    assert.deepEqual(await submit(db3.issueLease("b"), ""), { published: 0, pending: 1 });
    assert.equal(db3.snapshots[0].payload, undefined);
    assert.equal(db3.snapshots[0].signature, undefined);
  });

  await t.test("unchanged week matching events_hash renews immediately even from a single phone", async (t) => {
    const db = createMockDb();
    t.mock.method(globalThis, "fetch", db.fakeFetch);

    // Establish a confirmed snapshot via phone A + phone B
    await submit(db.issueLease("a"), "1.1.1.1");
    assert.deepEqual(await submit(db.issueLease("b"), "2.2.2.2"), { published: 1, pending: 0 });
    const firstHash = db.snapshots[0].events_hash;
    assert.ok(typeof firstHash === "string" && firstHash.length === 64);

    // Introduce an unconfirmed pending change from a rogue phone C
    const tamperedWeeks = [{ weekStart: db.weekStart, events: [{ discipline: "Hacked", start: "00:00" }] }];
    assert.deepEqual(await submit(db.issueLease("c", tamperedWeeks), "3.3.3.3"), { published: 0, pending: 1 });
    assert.ok(db.snapshots[0].pending_hash);

    // Single phone A re-submits the unchanged events (even with reversed object key order and empty IP)
    const reorderedSameWeeks = [{ weekStart: db.weekStart, events: [{ start: "09:00", discipline: "Math" }] }];
    const beforeRenew = Date.now();
    assert.deepEqual(await submit(db.issueLease("a", reorderedSameWeeks), ""), { published: 1, pending: 0 });
    const afterRenew = Date.now();

    assert.equal(db.snapshots[0].events_hash, firstHash);
    assert.equal(db.snapshots[0].pending_hash, null);
    assert.equal(db.snapshots[0].pending_install, null);
    assert.equal(db.snapshots[0].pending_ip, null);
    const refreshedMs = Date.parse(String(db.groups[0].refreshed_at));
    assert.ok(refreshedMs >= beforeRenew && refreshedMs <= afterRenew);
  });

  await t.test("refreshed_at policy: brand-new group stays null on pending; existing group sets ~25 min ago", async (t) => {
    // 1. Brand-new group (refreshed_at == null) with pending write keeps refreshed_at: null
    const freshDb = createMockDb({ refreshedAt: null });
    t.mock.method(globalThis, "fetch", freshDb.fakeFetch);
    assert.deepEqual(await submit(freshDb.issueLease("a"), "1.1.1.1"), { published: 0, pending: 1 });
    assert.equal(freshDb.groups[0].refreshed_at, null);

    // 2. Existing/confirmed group (refreshed_at != null) with pending week sets refreshed_at ~25 min ago
    const existingDb = createMockDb({ refreshedAt: "2026-01-01T10:00:00.000Z" });
    t.mock.method(globalThis, "fetch", existingDb.fakeFetch);
    const beforePending = Date.now();
    assert.deepEqual(await submit(existingDb.issueLease("a"), "1.1.1.1"), { published: 0, pending: 1 });
    const afterPending = Date.now();

    assert.equal(typeof existingDb.groups[0].refreshed_at, "string");
    const scheduledMs = Date.parse(String(existingDb.groups[0].refreshed_at));
    const twentyFiveMin = 25 * 60_000;
    assert.ok(
      scheduledMs >= beforePending - twentyFiveMin && scheduledMs <= afterPending - twentyFiveMin,
      `expected refreshed_at ~25 min ago, got delta ${Date.now() - scheduledMs}ms`,
    );

    // 3. Brand-new group that confirms 1 week and leaves 1 week pending also sets refreshed_at ~25 min ago
    const mixedDb = createMockDb({ refreshedAt: null });
    t.mock.method(globalThis, "fetch", mixedDb.fakeFetch);
    const week1 = mixedDb.weekStart;
    const week2 = addDays(week1, 7);
    await submit(mixedDb.issueLease("a", [{ weekStart: week1, events: [{ discipline: "Math" }] }]), "1.1.1.1");
    const beforeMixed = Date.now();
    assert.deepEqual(
      await submit(
        mixedDb.issueLease("b", [
          { weekStart: week1, events: [{ discipline: "Math" }] },
          { weekStart: week2, events: [{ discipline: "Physics" }] },
        ]),
        "2.2.2.2",
      ),
      { published: 1, pending: 1 },
    );
    const afterMixed = Date.now();
    const mixedRefreshedMs = Date.parse(String(mixedDb.groups[0].refreshed_at));
    assert.ok(mixedRefreshedMs >= beforeMixed - twentyFiveMin && mixedRefreshedMs <= afterMixed - twentyFiveMin);
  });

  await t.test("final tracked_groups PATCH filters lease_token=is.null so a concurrent lease is never clobbered", async (t) => {
    const concurrentLease = crypto.randomUUID();
    const concurrentUntil = new Date(Date.now() + 180_000).toISOString();
    let injectedConcurrentLease = false;

    const db = createMockDb({
      refreshedAt: "2026-01-01T10:00:00.000Z",
      onAfterRequest(req, state) {
        // Right after phone A claims (clears) its lease_token, simulate want_schedule handing a new lease to phone B.
        if (
          !injectedConcurrentLease &&
          req.table === "tracked_groups" &&
          req.method === "PATCH" &&
          Object.hasOwn(req.body as object, "lease_token")
        ) {
          injectedConcurrentLease = true;
          Object.assign(state.groups[0], {
            lease_token: concurrentLease,
            lease_install: "phone-b",
            lease_until: concurrentUntil,
          });
        }
      },
    });
    t.mock.method(globalThis, "fetch", db.fakeFetch);

    assert.deepEqual(await submit(db.issueLease("phone-a"), "1.1.1.1"), { published: 0, pending: 1 });

    // Inspect the final tracked_groups PATCH
    const finalPatch = db.requests.at(-1)!;
    assert.equal(finalPatch.table, "tracked_groups");
    assert.equal(finalPatch.method, "PATCH");
    assert.equal(finalPatch.url.searchParams.get("lease_token"), "is.null");
    assert.ok(finalPatch.rawUrl.includes("&lease_token=is.null"));

    // Verify phone B's concurrent lease and metadata were NOT clobbered by phone A
    assert.equal(db.groups[0].lease_token, concurrentLease);
    assert.equal(db.groups[0].lease_install, "phone-b");
    assert.equal(db.groups[0].lease_until, concurrentUntil);
    assert.equal(db.groups[0].refreshed_at, "2026-01-01T10:00:00.000Z");
  });

  await t.test("curator override soft policy selects only OVERRIDE_COLUMNS and omits created_by/updated_at from signed payload", async (t) => {
    const week1 = currentMondayUtc();
    const week2 = addDays(week1, 7);
    const week3 = addDays(week1, 14);

    const db = createMockDb({
      overrides: [
        {
          id: "ovr-1",
          group_name: "test-group",
          date: addDays(week1, 2), // Wednesday of week 1
          start_time: "09:00",
          action: "replace",
          new_start_time: "10:30",
          end_time: "12:00",
          discipline: "Algorithms",
          type: "lecture",
          classroom: "401",
          teachers: ["Prof. Smirnov"],
          comment: "Moved room",
          online_url: null,
          created_by: "secret-curator-user-id-1",
          updated_at: "2026-04-01T08:00:00Z",
        },
        {
          id: "ovr-2",
          group_name: "test-group",
          date: addDays(week2, 4), // Friday of week 2
          start_time: "13:00",
          action: "cancel",
          new_start_time: null,
          end_time: null,
          discipline: "Physics",
          type: "seminar",
          classroom: null,
          teachers: [],
          comment: "Holiday",
          online_url: "https://meet.example.invalid/abc",
          created_by: "secret-curator-user-id-2",
          updated_at: "2026-04-02T09:00:00Z",
        },
        {
          id: "ovr-outside",
          group_name: "test-group",
          date: addDays(week3, 1), // Outside submitted weeks
          start_time: "09:00",
          action: "cancel",
          new_start_time: null,
          end_time: null,
          discipline: "History",
          type: "lecture",
          classroom: null,
          teachers: [],
          comment: null,
          online_url: null,
          created_by: "secret-curator-user-id-3",
          updated_at: "2026-04-03T10:00:00Z",
        },
      ],
    });
    t.mock.method(globalThis, "fetch", db.fakeFetch);

    const twoWeeks = [
      { weekStart: week1, events: [{ discipline: "Math", start: "09:00" }] },
      { weekStart: week2, events: [{ discipline: "Physics", start: "13:00" }] },
    ];

    // Confirm both weeks with two independent phones
    assert.deepEqual(await submit(db.issueLease("a", twoWeeks), "1.1.1.1"), { published: 0, pending: 2 });
    assert.deepEqual(await submit(db.issueLease("b", twoWeeks), "2.2.2.2"), { published: 2, pending: 0 });

    const overrideReqs = db.requests.filter((r) => r.table === "schedule_overrides");
    assert.equal(overrideReqs.length, 2);
    for (const req of overrideReqs) {
      const select = req.url.searchParams.get("select") ?? "";
      const cols = select.split(",");
      assert.deepEqual(cols, [...EXPECTED_OVERRIDE_COLUMNS]);
      assert.equal(cols.includes("created_by"), false);
      assert.equal(cols.includes("updated_at"), false);
      assert.equal(cols.includes("*"), false);
      assert.equal(req.url.searchParams.get("order"), "updated_at.asc");
      assert.deepEqual(req.url.searchParams.getAll("date").sort(), [`gte.${week1}`, `lte.${addDays(week2, 6)}`]);
    }

    // Verify signed snapshots contain only per-week overrides and strictly only OVERRIDE_COLUMNS
    assert.equal(db.snapshots.length, 2);
    const snap1 = db.snapshots.find((s) => s.week_start === week1)!;
    const snap2 = db.snapshots.find((s) => s.week_start === week2)!;

    for (const [snap, expectedId] of [
      [snap1, "ovr-1"],
      [snap2, "ovr-2"],
    ] as const) {
      const payloadStr = String(snap.payload);
      const sigStr = String(snap.signature);
      assert.equal(payloadStr.includes("created_by"), false);
      assert.equal(payloadStr.includes("updated_at"), false);
      assert.equal(payloadStr.includes("secret-curator-user-id"), false);

      const parsed = JSON.parse(payloadStr) as { overrides: Record<string, unknown>[] };
      assert.equal(parsed.overrides.length, 1);
      assert.equal(parsed.overrides[0].id, expectedId);
      assert.deepEqual(Object.keys(parsed.overrides[0]).sort(), [...EXPECTED_OVERRIDE_COLUMNS].sort());

      const sigBytes = Uint8Array.from(atob(sigStr), (c) => c.charCodeAt(0));
      assert.equal(
        await crypto.subtle.verify(
          { name: "ECDSA", hash: "SHA-256" },
          pair.publicKey,
          sigBytes,
          new TextEncoder().encode(payloadStr),
        ),
        true,
      );
    }
  });
});
