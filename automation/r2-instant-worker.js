/**
 * Cloudflare Worker: Instant R2 inbox/ -> GitHub Actions trigger.
 *
 * Attach this Worker to a Cloudflare Queue receiving R2 Event Notifications
 * for `object-create` events filtered to prefix `inbox/`.
 *
 * Secrets required (`wrangler secret put`):
 *   GITHUB_TOKEN  — GitHub PAT with `Contents: Read and write` (or classic `repo` scope)
 *
 * Optional vars in wrangler.toml:
 *   GITHUB_REPO   — e.g. "aryanraut53-design/Kinetix-Mods"
 */
export default {
  // Queue consumer for R2 Event Notifications (recommended for instant publish)
  async queue(batch, env) {
    const repo = env.GITHUB_REPO || "aryanraut53-design/Kinetix-Mods";
    const token = env.GITHUB_TOKEN;
    if (!token) {
      console.error("Missing GITHUB_TOKEN secret");
      return;
    }

    let shouldTrigger = false;
    for (const message of batch.messages) {
      const body = message.body || {};
      const key = body?.object?.key || body?.key || "";
      if (!key || (key.startsWith("inbox/") && /\.apk$/i.test(key))) {
        shouldTrigger = true;
      }
      message.ack();
    }

    if (!shouldTrigger) return;
    await dispatchWorkflow(repo, token, { source: "r2-queue" });
  },

  // HTTP webhook fallback so any external scraper can POST here directly (without exposing a GitHub PAT in the scraper)
  async fetch(request, env) {
    if (request.method !== "POST") {
      return new Response("Kinetix R2 Instant Trigger is running.", { status: 200 });
    }
    const repo = env.GITHUB_REPO || "aryanraut53-design/Kinetix-Mods";
    const token = env.GITHUB_TOKEN;
    if (!token) {
      return new Response(JSON.stringify({ ok: false, error: "Missing GITHUB_TOKEN secret" }), {
        status: 500,
        headers: { "Content-Type": "application/json" },
      });
    }
    if (env.WEBHOOK_SECRET) {
      const auth = request.headers.get("Authorization") || "";
      if (auth !== `Bearer ${env.WEBHOOK_SECRET}`) {
        return new Response(JSON.stringify({ ok: false, error: "Unauthorized" }), {
          status: 401,
          headers: { "Content-Type": "application/json" },
        });
      }
    }
    const res = await dispatchWorkflow(repo, token, { source: "scraper-webhook" });
    return new Response(JSON.stringify({ ok: res.ok, status: res.status }), {
      status: res.ok ? 202 : 502,
      headers: { "Content-Type": "application/json" },
    });
  },
};

async function dispatchWorkflow(repo, token, clientPayload) {
  const url = `https://api.github.com/repos/${repo}/dispatches`;
  const res = await fetch(url, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${token}`,
      Accept: "application/vnd.github+json",
      "Content-Type": "application/json",
      "User-Agent": "Kinetix-R2-Instant-Trigger/1.0",
    },
    body: JSON.stringify({
      event_type: "r2-upload",
      client_payload: clientPayload,
    }),
  });
  if (!res.ok) {
    console.error("GitHub dispatch failed:", res.status, await res.text());
  }
  return res;
}
