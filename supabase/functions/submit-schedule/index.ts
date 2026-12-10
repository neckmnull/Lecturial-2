// Lecturial 2: takes a group's weeks from the phone that holds the refresh lease (see want_schedule in
// supabase/schema.sql) and publishes them, signed, to schedule_snapshots.
//
// The site answers only Russian addresses, so phones load it and this function only checks, confirms and signs:
//   - an unchanged week (same hash of the site's events) is renewed at once;
//   - a changed week is published only when a second phone (another installation and another IP) brings the same
//     version, so one faked app can't change a group's schedule for everybody; until then the old one stays.
// Curators' changes are bundled into each signed week, so a week passed on over Bluetooth carries them too.
//
// Secrets (Edge Functions → Secrets): SERVICE_KEY (the project's sb_secret_… key), SIGNING_KEY (the private JWK from
// keystore/snapshot-signing-key.jwk). Deploy with "Verify JWT" off: the lease token is the check.

const DB = Deno.env.get("SUPABASE_URL")!;
const KEY = Deno.env.get("SERVICE_KEY")!;
const MAX_BODY = 1_500_000;
const MAX_WEEKS = 6;
const LEASE_GRACE_MS = 60_000;

type Week = { weekStart: string; events: unknown };
type Row = { week_start: string; events_hash: string | null; pending_hash: string | null; pending_install: string | null; pending_ip: string | null };

Deno.serve(async (req) => {
  if (req.method !== "POST") return new Response("POST only", { status: 405 });
  const text = await readBounded(req, MAX_BODY);
  if (text === null) return new Response("too large", { status: 413 });
  try {
    const body = JSON.parse(text);
    const ip = (req.headers.get("x-forwarded-for") ?? "").split(",")[0].trim();
    return Response.json(await submit(body, ip));
  } catch (e) {
    const status = e instanceof Refused ? 403 : e instanceof Invalid || e instanceof SyntaxError ? 400 : 500;
    if (status === 500) console.error(e);
    // A database error stays in the log: its text names tables and columns.
    return Response.json({ error: status === 500 ? "internal error" : String(e?.message ?? e) }, { status });
  }
});

/** The body as text, or null past [max] bytes: Content-Length can be missing (chunked) or wrong. */
async function readBounded(req: Request, max: number): Promise<string | null> {
  if (Number(req.headers.get("content-length") ?? 0) > max) return null;
  const chunks: Uint8Array[] = [];
  let size = 0;
  for await (const chunk of req.body ?? []) {
    size += chunk.length;
    if (size > max) return null;
    chunks.push(chunk);
  }
  const all = new Uint8Array(size);
  let at = 0;
  for (const c of chunks) { all.set(c, at); at += c.length; }
  return new TextDecoder().decode(all);
}

class Refused extends Error {}
class Invalid extends Error {}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** What a pair becomes, as schedule_changes gives it: never who changed it or when (the soft policy). */
const OVERRIDE_COLUMNS = "id,group_name,date,start_time,action,new_start_time,end_time,discipline,type,classroom,teachers,comment,online_url";

export async function submit(body: { group?: string; lease?: string; install?: string; weeks?: Week[] }, ip: string) {
  const { group, lease, install, weeks } = body;
  if (typeof group !== "string" || typeof lease !== "string" || typeof install !== "string") throw new Invalid("fields");
  if (!UUID.test(lease)) throw new Invalid("lease");
  if (!Array.isArray(weeks) || weeks.length === 0 || weeks.length > MAX_WEEKS) throw new Invalid("weeks");
  const today = new Date().toISOString().slice(0, 10);
  for (const w of weeks) {
    if (typeof w?.weekStart !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(w.weekStart) || mondayOf(w.weekStart) !== w.weekStart)
      throw new Invalid("weekStart");
    if (Math.abs(daysBetween(today, w.weekStart)) > 70) throw new Invalid("week out of range");
    if (w.events === null || typeof w.events !== "object") throw new Invalid("events");
  }

  // The lease is used up here, in one conditional update: a second request with it finds no row. lease_until stays,
  // so want_schedule hands out no other lease while this one is at work.
  const [g] = await rest(
    `tracked_groups?select=refreshed_at&group_name=eq.${enc(group)}&lease_token=eq.${lease}&lease_install=eq.${enc(install)}` +
      `&lease_until=gte.${enc(new Date(Date.now() - LEASE_GRACE_MS).toISOString())}`,
    "PATCH", { lease_token: null }, "return=representation",
  );
  if (!g) throw new Refused("no lease");

  const sorted = [...weeks].sort((a, b) => a.weekStart.localeCompare(b.weekStart));
  const from = sorted[0].weekStart, to = addDays(sorted[sorted.length - 1].weekStart, 6);
  const existing: Row[] = await rest(
    `schedule_snapshots?select=week_start,events_hash,pending_hash,pending_install,pending_ip` +
      `&group_name=eq.${enc(group)}&week_start=gte.${from}&week_start=lte.${sorted[sorted.length - 1].weekStart}`,
  );
  const overrides = await rest(`schedule_overrides?select=${OVERRIDE_COLUMNS}&group_name=eq.${enc(group)}&date=gte.${from}&date=lte.${to}&order=updated_at.asc`);
  const signer = await crypto.subtle.importKey(
    "jwk", JSON.parse(Deno.env.get("SIGNING_KEY")!), { name: "ECDSA", namedCurve: "P-256" }, false, ["sign"],
  );

  const now = new Date().toISOString();
  let published = 0, pending = 0;
  for (const w of sorted) {
    const hash = await sha256(JSON.stringify(canonical(w.events)));
    const row = existing.find((r) => r.week_start === w.weekStart);
    // Without an IP on both sides there's no second phone to tell apart: the version keeps waiting.
    const confirmed = !!ip && !!row?.pending_ip && row.pending_hash === hash && row.pending_install !== install && row.pending_ip !== ip;
    if (row?.events_hash === hash || confirmed) {
      const payload = JSON.stringify({
        v: 1, group, weekStart: w.weekStart, fetchedAt: now, data: { events: w.events },
        overrides: overrides.filter((o: { date: string }) => o.date >= w.weekStart && o.date <= addDays(w.weekStart, 6)),
      });
      const sig = new Uint8Array(await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, signer, new TextEncoder().encode(payload)));
      await rest("schedule_snapshots?on_conflict=group_name,week_start", "POST", {
        group_name: group, week_start: w.weekStart, payload, signature: btoa(String.fromCharCode(...sig)), fetched_at: now,
        events_hash: hash, pending_hash: null, pending_install: null, pending_ip: null, pending_at: null,
      }, "resolution=merge-duplicates,return=minimal");
      published++;
    } else {
      // A new or changed version: kept aside until another phone brings the same one.
      const fields = { pending_hash: hash, pending_install: install, pending_ip: ip || null, pending_at: now };
      if (row) await rest(`schedule_snapshots?group_name=eq.${enc(group)}&week_start=eq.${w.weekStart}`, "PATCH", fields);
      else await rest("schedule_snapshots", "POST", { group_name: group, week_start: w.weekStart, ...fields }, "return=minimal");
      pending++;
    }
  }
  // A week waiting for confirmation makes the group stale again in about 5 minutes, for another phone to come.
  // A group never published stays unrefreshed until something is: the refresher still checks the site knows it,
  // so one phone can't keep a made-up group in the queue.
  const refreshed = published === 0 && !g.refreshed_at ? null
    : pending > 0 ? new Date(Date.now() - 25 * 60_000).toISOString() : now;
  // Unless want_schedule gave the group a new lease meanwhile (this one ran out): that one is left alone.
  await rest(`tracked_groups?group_name=eq.${enc(group)}&lease_token=is.null`, "PATCH", {
    refreshed_at: refreshed, lease_until: null, lease_install: null,
  });
  return { published, pending };
}

/** Same value, keys sorted: the site's JSON can list keys in another order without anything changing. */
export function canonical(v: unknown): unknown {
  if (Array.isArray(v)) return v.map(canonical);
  if (v && typeof v === "object") {
    return Object.fromEntries(Object.keys(v as object).sort().map((k) => [k, canonical((v as Record<string, unknown>)[k])]));
  }
  return v;
}

async function sha256(text: string): Promise<string> {
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text)));
  return [...digest].map((b) => b.toString(16).padStart(2, "0")).join("");
}

async function rest(path: string, method = "GET", body?: unknown, prefer?: string) {
  const res = await fetch(`${DB}/rest/v1/${path}`, {
    method,
    headers: { apikey: KEY, Authorization: `Bearer ${KEY}`, "Content-Type": "application/json", ...(prefer ? { Prefer: prefer } : {}) },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (!res.ok) throw new Error(`${method} ${path.split("?")[0]}: HTTP ${res.status} ${await res.text()}`);
  const text = await res.text();
  return text ? JSON.parse(text) : null;
}

const enc = (s: string) => encodeURIComponent(s);

function mondayOf(iso: string): string {
  const date = new Date(iso + "T00:00:00Z");
  date.setUTCDate(date.getUTCDate() - ((date.getUTCDay() + 6) % 7));
  return date.toISOString().slice(0, 10);
}

function addDays(iso: string, days: number): string {
  const date = new Date(iso + "T00:00:00Z");
  date.setUTCDate(date.getUTCDate() + days);
  return date.toISOString().slice(0, 10);
}

const daysBetween = (a: string, b: string) => Math.round((Date.parse(b) - Date.parse(a)) / 86_400_000);
