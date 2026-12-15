// Lecturial 2: lets the navigator open only for students signed in to their personal account (lks.siriusuniversity.ru).
//
// The building data (rooms, passages, Wi-Fi radio map) is not in git and not in the APK. tools/navi_pack.py encrypts it
// (AES-256-GCM) into one file in Supabase Storage under a random name. This function, called by the app over HTTPS with
// the student's short LKS session cookies (never the long-lived «remember me» one), opens the LKS dashboard with them; only when it is a signed-in account page does it
// answer with the pack's address and key. It runs in Yandex Cloud because the university's sites answer only Russian
// addresses.
//
// The cookies are used for that one request and forgotten: never logged, stored or forwarded anywhere else.
//
// Environment (both secrets better from Lockbox): NAVI_URL (printed by tools/navi_pack.py), NAVI_KEY (keystore/navi-pack.key).
// Public invocation (the app calls it without a Yandex account); POST {"lks": "<cookie header>"}.

const LKS = "https://lks.siriusuniversity.ru";
const AGENT = "Lecturial/1.0 (navigator access check)";

const answer = (status, body) => ({
  statusCode: status,
  headers: { "Content-Type": "application/json", "Cache-Control": "no-store" },
  body: JSON.stringify(body),
});

// A signed-in dashboard: not bounced to /login, and the Livewire page with the account's notifications menu.
async function signedIn(cookie) {
  const res = await fetch(`${LKS}/dashboard`, {
    headers: { Cookie: cookie, "User-Agent": AGENT },
    redirect: "follow",
    signal: AbortSignal.timeout(15000),
  });
  const end = new URL(res.url);
  if (!res.ok || end.origin !== new URL(LKS).origin || end.pathname.startsWith("/login")) return false;
  const html = await res.text();
  return html.includes("wire:initial-data") && html.includes("user-notifications-menu");
}

module.exports.handler = async (event) => {
  if (event.httpMethod && event.httpMethod !== "POST") return answer(405, { error: "POST only" });
  let cookie = "";
  try {
    const raw = event.isBase64Encoded ? Buffer.from(event.body || "", "base64").toString() : event.body || "{}";
    const lks = JSON.parse(raw)?.lks;
    cookie = typeof lks === "string" ? lks.trim() : "";
  } catch (e) {
    return answer(400, { error: "bad request" });
  }
  // a cookie header: printable, no line breaks (nothing else may reach the request to the account)
  if (!cookie || cookie.length > 8192 || !/^[\x20-\x7e]+$/.test(cookie)) return answer(400, { error: "no session" });
  // The app sends only the short session; a «remember me» cookie (signs in again for months) is never used here.
  cookie = cookie.split(";").map((c) => c.trim()).filter((c) => c && !c.startsWith("remember_")).join("; ");
  if (!cookie) return answer(400, { error: "no session" });
  let ok = false;
  try {
    ok = await signedIn(cookie);
  } catch (e) {
    return answer(502, { error: "lks unreachable" });
  }
  if (!ok) return answer(403, { error: "not signed in" });
  return answer(200, { url: process.env.NAVI_URL, key: process.env.NAVI_KEY });
};
