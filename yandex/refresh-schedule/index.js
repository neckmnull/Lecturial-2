// Lecturial 2: refreshes the shared schedule cache in Supabase from Yandex Cloud Functions (Node.js 22).
//
// The schedule site answers only Russian addresses, so this runs in Yandex Cloud (Russia), not in Supabase (US).
// A timer trigger calls it every 5 minutes except at night (01–06 Moscow). Each run takes up to MAX_GROUPS of the
// groups the app asked for in the last two weeks whose weeks are older than STALE_MINUTES, loads them in one site
// session, signs each week (ECDSA P-256 / SHA-256, raw r‖s) and publishes it. While it keeps groups fresh, phones
// get no refresh leases from want_schedule; if it stops, phones take over (see supabase/schema.sql).
//
// It speaks the site's Livewire protocol as the app's SiriusScheduleDataSource does and stores the site's own events
// JSON, which the app parses with LivewireEventParser: one parser for both.
//
// Least privilege: no project secret key here. It reaches Supabase with the app's publishable key and a refresher
// token that opens only the refresher_* functions in supabase/schema.sql (stale groups, their curators' changes,
// publishing weeks, dropping a made-up group).
//
// Environment (the two secrets better from Lockbox): SUPABASE_URL, SUPABASE_KEY (sb_publishable_…), REFRESHER_TOKEN,
// SIGNING_KEY (the private JWK from keystore/snapshot-signing-key.jwk). DRY_RUN=<group> loads that one group and
// prints a summary, writing nothing.

const SITE = "https://schedule.siriusuniversity.ru/";
const AGENT = "Lecturial/1.0 (shared cache; schedule client)";
const MAX_GROUPS = 8;
const STALE_MINUTES = 28;
const WANTED_DAYS = 14;
const WEEKS_BACK = 1;
const WEEKS_AHEAD = 2;
// The site sometimes thinks for 20 s over one week; a stuck request still ends.
const SITE_TIMEOUT = 30000;

module.exports.handler = async () => {
  const dry = process.env.DRY_RUN;
  if (dry) return { statusCode: 200, body: JSON.stringify(await dryRun(dry)) };
  const hour = (new Date().getUTCHours() + 3) % 24;
  if (hour >= 1 && hour < 6) return { statusCode: 200, body: '{"skipped":"night"}' };
  return { statusCode: 200, body: JSON.stringify(await refresh()) };
};

async function refresh() {
  const groups = await rpc("refresher_stale_groups", { p_limit: MAX_GROUPS, p_stale_minutes: STALE_MINUTES, p_wanted_days: WANTED_DAYS });
  if (groups.length === 0) return { refreshed: [] };
  const signer = await crypto.subtle.importKey(
    "jwk", JSON.parse(process.env.SIGNING_KEY), { name: "ECDSA", namedCurve: "P-256" }, false, ["sign"],
  );
  const site = await Livewire.open();
  const refreshed = [], dropped = [], failed = [];
  for (const { group_name: group, refreshed_at } of groups) {
    try {
      // A group never loaded before is first looked up on the site, so made-up names don't make it load anything.
      if (!refreshed_at && !(await site.exists(group))) {
        await rpc("refresher_drop", { p_group: group });
        dropped.push(group);
        continue;
      }
      const weeks = await site.weeks(group);
      const from = weeks[0].weekStart, to = addDays(weeks[weeks.length - 1].weekStart, 6);
      const overrides = await rpc("refresher_overrides", { p_group: group, p_from: from, p_to: to });
      const fetchedAt = new Date().toISOString();
      const signed = [];
      for (const w of weeks) {
        const payload = JSON.stringify({
          v: 1, group, weekStart: w.weekStart, fetchedAt, data: { events: w.events },
          // What the pairs become, not who changed them or when: nothing in a week tells it was edited by hand.
          overrides: overrides.filter((o) => o.date >= w.weekStart && o.date <= addDays(w.weekStart, 6))
            .map(({ created_by, updated_at, ...pair }) => pair),
        });
        const sig = Buffer.from(await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, signer, Buffer.from(payload, "utf8")));
        signed.push({
          week_start: w.weekStart, payload, signature: sig.toString("base64"),
          events_hash: await sha256(JSON.stringify(canonical(w.events))),
        });
      }
      await rpc("refresher_publish", { p_group: group, p_fetched_at: fetchedAt, p_weeks: signed });
      refreshed.push(group);
    } catch (e) {
      console.error(group, e);
      failed.push(group);
    }
  }
  return { refreshed, dropped, failed };
}

async function dryRun(group) {
  const site = await Livewire.open();
  const exists = await site.exists(group);
  const weeks = exists ? await site.weeks(group) : [];
  return { group, exists, weeks: weeks.map((w) => `${w.weekStart}: ${Object.values(w.events || {}).flat().length}`) };
}

/** One session on the schedule site: cookies, CSRF token and the Livewire component's state, as in the app. */
class Livewire {
  constructor(fingerprint, memo, token, cookies) {
    this.fingerprint = fingerprint; this.memo = memo; this.token = token; this.cookies = cookies; this.requestId = 0;
  }

  static async open() {
    const cookies = new Map();
    const res = await fetch(SITE, { headers: { "User-Agent": AGENT }, signal: AbortSignal.timeout(SITE_TIMEOUT) });
    if (!res.ok) throw new Error(`site HTTP ${res.status}`);
    keepCookies(cookies, res);
    const html = await res.text();
    const initial = html.match(/wire:initial-data="([^"]+)"/)?.[1];
    const token = html.match(/window\.livewire_token\s*=\s*'([^']+)'/)?.[1];
    if (!initial || !token) throw new Error("site has no Livewire state");
    const root = JSON.parse(decodeEntities(initial));
    return new Livewire(root.fingerprint, root.serverMemo, token, cookies);
  }

  /** The site's own group search, as the app's fetchGroups does: the name must come back exactly. */
  async exists(group) {
    const res = await this.update({ type: "syncInput", payload: { id: `lecturial-${this.requestId++}`, name: "search", value: group } });
    const html = res?.effects?.html ?? "";
    const found = [...html.matchAll(/data-group\s*=\s*(["'])(.*?)\1/gi)].map((m) => decodeEntities(m[2]).trim());
    return found.includes(group);
  }

  /**
   * WEEKS_BACK weeks before this week (Moscow time) to WEEKS_AHEAD after it. As in the app, the walk starts from the
   * date the site answers "set" with (a session reused for several groups may not be on this week any more).
   */
  async weeks(group) {
    let data = await this.call("set", [group]);
    const first = addDays(mondayOfIso(new Date(Date.now() + 3 * 3_600_000).toISOString().slice(0, 10)), -7 * WEEKS_BACK);
    let steps = Math.round((Date.parse(first) - Date.parse(mondayOf(String(data.date)))) / (7 * 86_400_000));
    if (Math.abs(steps) > 104) throw new Error(`site week is ${steps} weeks away`);
    while (steps > 0) { data = await this.call("addWeek", []); steps--; }
    while (steps < 0) { data = await this.call("minusWeek", []); steps++; }
    const out = [{ weekStart: first, events: data.events ?? {} }];
    for (let i = 1; i <= WEEKS_BACK + WEEKS_AHEAD; i++) {
      data = await this.call("addWeek", []);
      out.push({ weekStart: addDays(first, 7 * i), events: data.events ?? {} });
    }
    return out;
  }

  async call(method, params) {
    await this.update({ type: "callMethod", payload: { id: `lecturial-${this.requestId++}`, method, params } });
    return this.memo.data;
  }

  async update(update) {
    const name = this.fingerprint.name || "main-grid";
    // the name comes from the page: keep the request (with the session cookie) on the component endpoint
    if (!/^[A-Za-z0-9._-]+$/.test(name) || name.includes("..")) throw new Error(`bad component name: ${name}`);
    const res = await fetch(`${SITE}livewire/message/${name}`, {
      signal: AbortSignal.timeout(SITE_TIMEOUT),
      method: "POST",
      headers: {
        "Content-Type": "application/json; charset=utf-8",
        "Accept": "text/html, application/xhtml+xml",
        "X-CSRF-TOKEN": this.token,
        "X-Livewire": "true",
        "Referer": SITE,
        "User-Agent": AGENT,
        "Cookie": [...this.cookies].map(([k, v]) => `${k}=${v}`).join("; "),
      },
      body: JSON.stringify({ fingerprint: this.fingerprint, serverMemo: this.memo, updates: [update] }),
    });
    if (!res.ok) throw new Error(`Livewire ${update.payload.method ?? update.type}: HTTP ${res.status}`);
    keepCookies(this.cookies, res);
    const body = await res.json();
    const patch = body.serverMemo;
    if (!patch) throw new Error("Livewire: no serverMemo");
    this.memo = { ...this.memo, ...patch, data: { ...(this.memo.data || {}), ...(patch.data || {}) } };
    return body;
  }
}

/** A refresher_* function in Supabase, called with the publishable key and the refresher token. */
async function rpc(name, args) {
  const res = await fetch(`${process.env.SUPABASE_URL}/rest/v1/rpc/${name}`, {
    method: "POST",
    headers: { apikey: process.env.SUPABASE_KEY, "Content-Type": "application/json" },
    signal: AbortSignal.timeout(15000),
    body: JSON.stringify({ p_token: process.env.REFRESHER_TOKEN, ...args }),
  });
  if (!res.ok) throw new Error(`${name}: HTTP ${res.status} ${await res.text()}`);
  const text = await res.text();
  return text ? JSON.parse(text) : null;
}

function keepCookies(jar, res) {
  for (const c of res.headers.getSetCookie()) {
    const [pair] = c.split(";");
    const at = pair.indexOf("=");
    if (at > 0) jar.set(pair.slice(0, at).trim(), pair.slice(at + 1).trim());
  }
}

/** Same value, keys sorted: the hash a phone's upload is compared with in submit-schedule. */
function canonical(v) {
  if (Array.isArray(v)) return v.map(canonical);
  if (v && typeof v === "object") return Object.fromEntries(Object.keys(v).sort().map((k) => [k, canonical(v[k])]));
  return v;
}

async function sha256(text) {
  return Buffer.from(await crypto.subtle.digest("SHA-256", Buffer.from(text, "utf8"))).toString("hex");
}

const NAMED = { "&quot;": '"', "&#039;": "'", "&apos;": "'", "&lt;": "<", "&gt;": ">", "&amp;": "&" };
// one pass (so "&amp;#39;" stays "&#39;"); a code point out of range is dropped instead of throwing
const decodeEntities = (s) => s.replace(/&(?:quot|#039|apos|lt|gt|amp|#(\d+)|#[xX]([0-9a-fA-F]+));/g, (m, dec, hex) => {
  if (dec === undefined && hex === undefined) return NAMED[m];
  const cp = dec !== undefined ? Number(dec) : parseInt(hex, 16);
  return cp <= 0x10ffff ? String.fromCodePoint(cp) : "";
});

const enc = (s) => encodeURIComponent(s);

/** The site's "dd.MM.yyyy" → the ISO date of that week's Monday. */
function mondayOf(siteDate) {
  const [d, m, y] = siteDate.split(".").map(Number);
  if (!d || !m || !y) throw new Error(`site date ${siteDate}`);
  return mondayOfIso(`${y}-${String(m).padStart(2, "0")}-${String(d).padStart(2, "0")}`);
}

function mondayOfIso(iso) {
  const date = new Date(iso + "T00:00:00Z");
  date.setUTCDate(date.getUTCDate() - ((date.getUTCDay() + 6) % 7));
  return date.toISOString().slice(0, 10);
}

function addDays(iso, days) {
  const date = new Date(iso + "T00:00:00Z");
  date.setUTCDate(date.getUTCDate() + days);
  return date.toISOString().slice(0, 10);
}
