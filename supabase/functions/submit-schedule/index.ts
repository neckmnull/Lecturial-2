import { clientIp, Invalid, MAX_BODY, readBounded, Refused, submit } from "./submit.ts";

Deno.serve(async (req) => {
  if (req.method !== "POST") return new Response("POST only", { status: 405 });
  const text = await readBounded(req, MAX_BODY);
  if (text === null) return new Response("too large", { status: 413 });
  try {
    const body = JSON.parse(text);
    return Response.json(await submit(body, clientIp(req.headers)));
  } catch (e) {
    const status = e instanceof Refused ? 403 : e instanceof Invalid || e instanceof SyntaxError ? 400 : 500;
    if (status === 500) console.error(e);
    // A database error stays in the log: its text names tables and columns.
    return Response.json({ error: status === 500 ? "internal error" : String(e?.message ?? e) }, { status });
  }
});
