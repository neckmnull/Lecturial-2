import assert from "node:assert/strict";
import { test } from "node:test";
import { clientIp, Refused, submit } from "./submit.ts";

type DbRow = Record<string, string | null>;

function database() {
  const groups: DbRow[] = [{ group_name: "test-group", refreshed_at: null }];
  const snapshots: DbRow[] = [];
  const monday = new Date();
  monday.setUTCDate(monday.getUTCDate() - ((monday.getUTCDay() + 6) % 7));
  const weekStart = monday.toISOString().slice(0, 10);
  const weeks = [{ weekStart, events: [{ discipline: "Math", start: "09:00" }] }];

  function request(install: string) {
    const lease = crypto.randomUUID();
    Object.assign(groups[0], {
      lease_token: lease, lease_install: install, lease_until: new Date(Date.now() + 90_000).toISOString(),
    });
    return { group: "test-group", lease, install, weeks };
  }

  const fakeFetch: typeof fetch = async (input, init) => {
    const url = new URL(String(input));
    assert.equal(url.origin, "https://database.invalid");
    const table = url.pathname.replace("/rest/v1/", "");
    const method = init?.method ?? "GET";
    const body = init?.body === undefined ? undefined : JSON.parse(String(init.body));
    const matches = (row: DbRow) => [...url.searchParams].every(([key, filter]) => {
      if (["select", "order", "on_conflict"].includes(key)) return true;
      const dot = filter.indexOf(".");
      const op = filter.slice(0, dot), value = filter.slice(dot + 1);
      if (op === "eq") return row[key] === value;
      if (op === "is" && value === "null") return row[key] == null;
      if (op === "gte") return row[key] != null && row[key] >= value;
      if (op === "lte") return row[key] != null && row[key] <= value;
      assert.fail(`Unexpected filter: ${filter}`);
    });

    if (table === "tracked_groups" && method === "PATCH") {
      if (Object.hasOwn(body, "lease_token")) {
        assert.deepEqual([...url.searchParams.keys()].sort(),
          ["group_name", "lease_install", "lease_token", "lease_until", "select"]);
        assert.equal(body.lease_token, null);
      }
      const matched = groups.filter(matches);
      matched.forEach((row) => Object.assign(row, body));
      return Response.json(matched);
    }
    if (table === "schedule_snapshots") {
      if (method === "GET") return Response.json(snapshots.filter(matches));
      if (method === "POST") {
        const existing = snapshots.find((row) => row.group_name === body.group_name && row.week_start === body.week_start);
        if (existing) {
          assert.equal(url.searchParams.get("on_conflict"), "group_name,week_start");
          Object.assign(existing, body);
        } else snapshots.push(body);
        return new Response(null, { status: 204 });
      }
      if (method === "PATCH") {
        snapshots.filter(matches).forEach((row) => Object.assign(row, body));
        return new Response(null, { status: 204 });
      }
    }
    if (table === "schedule_overrides" && method === "GET") return Response.json([]);
    assert.fail(`Unexpected request: ${method} ${table}`);
  };
  return { groups, snapshots, request, fakeFetch, weeks };
}

test("submit requires a lease and independent phone confirmation", async (t) => {
  const pair = await crypto.subtle.generateKey({ name: "ECDSA", namedCurve: "P-256" }, true, ["sign", "verify"]);
  const env: Record<string, string> = {
    SUPABASE_URL: "https://database.invalid", SERVICE_KEY: "test-service-key",
    SIGNING_KEY: JSON.stringify(await crypto.subtle.exportKey("jwk", pair.privateKey)),
  };
  const runtime = globalThis as unknown as { Deno?: { env: { get(name: string): string | undefined } } };
  if (!runtime.Deno) {
    runtime.Deno = { env: { get: (name) => env[name] } };
    t.after(() => { delete runtime.Deno; });
  } else {
    t.mock.method(runtime.Deno.env, "get", (name: string) => env[name]);
  }

  await t.test("a changed week from phone A stays pending without publishing", async (t) => {
    const db = database();
    t.mock.method(globalThis, "fetch", db.fakeFetch);
    assert.deepEqual(await submit(db.request("a"), "1.1.1.1"), { published: 0, pending: 1 });
    assert.equal(db.snapshots.length, 1);
    assert.equal(db.snapshots[0].payload, undefined);
    assert.equal(db.snapshots[0].signature, undefined);
    assert.equal(db.snapshots[0].pending_install, "a");
    assert.equal(db.snapshots[0].pending_ip, "1.1.1.1");
    assert.equal(db.groups[0].refreshed_at, null);
  });

  for (const [name, install, ip, publishes] of [
    ["same installation at another IP stays pending", "a", "2.2.2.2", false],
    ["another installation at the same IP stays pending", "b", "1.1.1.1", false],
    ["another installation at another IP publishes a verifiable signature", "b", "2.2.2.2", true],
  ] as const) {
    await t.test(name, async (t) => {
      const db = database();
      t.mock.method(globalThis, "fetch", db.fakeFetch);
      await submit(db.request("a"), "1.1.1.1");
      assert.deepEqual(await submit(db.request(install), ip), { published: publishes ? 1 : 0, pending: publishes ? 0 : 1 });
      assert.equal(db.snapshots.length, 1);
      const row = db.snapshots[0];
      if (publishes) {
        assert.equal(row.pending_hash, null);
        assert.ok(row.payload && row.signature);
        assert.deepEqual(JSON.parse(row.payload).data.events, db.weeks[0].events);
        const signature = Uint8Array.from(atob(row.signature), (c) => c.charCodeAt(0));
        assert.equal(await crypto.subtle.verify({ name: "ECDSA", hash: "SHA-256" }, pair.publicKey,
          signature, new TextEncoder().encode(row.payload)), true);
      } else {
        assert.equal(row.payload, undefined);
        assert.equal(row.signature, undefined);
      }
    });
  }

  await t.test("missing, mismatched, expired and consumed leases are refused", async (t) => {
    const db = database();
    t.mock.method(globalThis, "fetch", db.fakeFetch);
    await assert.rejects(submit({ group: "test-group", lease: crypto.randomUUID(), install: "a", weeks: db.weeks }, "1.1.1.1"), Refused);
    const body = db.request("a");
    await assert.rejects(submit({ ...body, lease: crypto.randomUUID() }, "1.1.1.1"), Refused);
    await assert.rejects(submit({ ...body, install: "b" }, "1.1.1.1"), Refused);
    db.groups[0].lease_until = new Date(Date.now() - 120_000).toISOString();
    await assert.rejects(submit(body, "1.1.1.1"), Refused);
    assert.equal(db.snapshots.length, 0);
    const valid = db.request("a");
    await submit(valid, "1.1.1.1");
    await assert.rejects(submit(valid, "1.1.1.1"), Refused);
  });
});

test("clientIp prefers the trusted header and ignores spoofed first entries", () => {
  assert.equal(clientIp(new Headers({ "cf-connecting-ip": "3.3.3.3", "x-forwarded-for": "spoofed, 2.2.2.2" })), "3.3.3.3");
  assert.equal(clientIp(new Headers({ "x-forwarded-for": "spoofed, 1.1.1.1,  2.2.2.2 " })), "2.2.2.2");
  assert.equal(clientIp(new Headers({ "x-forwarded-for": "1.1.1.1" })), "1.1.1.1");
  assert.equal(clientIp(new Headers()), "");
});
