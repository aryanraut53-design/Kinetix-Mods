/**
 * Cloudflare Worker (100% FREE tier — NO Queues, NO Event Notifications, NO Paid Plan).
 *
 * Runs on a free 1-minute cron (`* * * * *`), checks your R2 bucket's `inbox/` folder
 * via the free native R2 binding, and triggers GitHub Actions (`repository_dispatch`)
 * ONLY when a `.apk` file is actually waiting.
 *
 * Also exposes a lightweight GET/POST HTTP endpoint for manual testing or status checks.
 *
 * One-time secret required:
 *   npx wrangler secret put GITHUB_TOKEN
 *   (GitHub PAT with Contents: Read & Write on aryanraut53-design/Kinetix-Mods)
 */
export default {
  // Free 1-minute cron trigger (1,440 runs/day out of 100,000 free/day)
  async scheduled(event, env, ctx) {
    ctx.waitUntil(checkInboxAndDispatch(env, "free-cron"));
  },

  // Manual check / webhook endpoint
  async fetch(request, env) {
    if (request.method === "POST") {
      if (env.WEBHOOK_SECRET) {
        const auth = request.headers.get("Authorization") || "";
        if (auth !== `Bearer ${env.WEBHOOK_SECRET}`) {
          return json({ ok: false, error: "Unauthorized" }, 401);
        }
      }
      const result = await checkInboxAndDispatch(env, "manual-webhook", /* force = */ true);
      return json(result, result.ok ? 200 : 502);
    }

    // GET: read-only status check showing how many APKs are currently waiting in inbox/
    const listed = await env.INBOX_BUCKET.list({ prefix: "inbox/", limit: 50 });
    const apks = (listed.objects || []).map((o) => o.key).filter((k) => /\.apk$/i.test(k));
    return json({
      ok: true,
      service: "kinetix-r2-instant-trigger",
      mode: "free-cron-1min",
      waitingApks: apks.length,
      files: apks,
    });
  },
};

async function checkInboxAndDispatch(env, source, force = false) {
  const repo = env.GITHUB_REPO || "aryanraut53-design/Kinetix-Mods";
  const token = env.GITHUB_TOKEN;
  if (!token) {
    console.error("Missing GITHUB_TOKEN secret");
    return { ok: false, error: "Missing GITHUB_TOKEN secret" };
  }

  let apkKeys = [];
  if (!force) {
    const listed = await env.INBOX_BUCKET.list({ prefix: "inbox/", limit: 25 });
    apkKeys = (listed.objects || []).map((o) => o.key).filter((k) => /\.apk$/i.test(k));
    if (apkKeys.length === 0) {
      return { ok: true, triggered: false, reason: "No APKs in inbox/" };
    }
  }

  const res = await fetch(`https://api.github.com/repos/${repo}/dispatches`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${token}`,
      Accept: "application/vnd.github+json",
      "Content-Type": "application/json",
      "User-Agent": "Kinetix-R2-Free-Cron-Trigger/1.0",
    },
    body: JSON.stringify({
      event_type: "r2-upload",
      client_payload: { source, count: apkKeys.length },
    }),
  });

  if (!res.ok) {
    const text = await res.text().catch(() => "");
    console.error("GitHub dispatch failed:", res.status, text);
    return { ok: false, triggered: false, status: res.status, error: text };
  }

  console.log(`Dispatched r2-upload (${apkKeys.length} APK(s)) from ${source}`);
  return { ok: true, triggered: true, status: res.status, files: apkKeys };
}

function json(body, status = 200) {
  return new Response(JSON.stringify(body, null, 2), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}
