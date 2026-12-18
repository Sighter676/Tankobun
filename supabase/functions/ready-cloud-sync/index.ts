const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
  "Content-Type": "application/json",
};

const MAX_PAYLOAD_BYTES = 2 * 1024 * 1024;
const ANILIST_VIEWER_QUERY = "query ReadYCloudViewer { Viewer { id } }";

function json(body: Record<string, unknown>, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: CORS_HEADERS,
  });
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

async function resolveAniListUserId(accessToken: string): Promise<number | null> {
  const response = await fetch("https://graphql.anilist.co", {
    method: "POST",
    headers: {
      "Authorization": `Bearer ${accessToken}`,
      "Content-Type": "application/json",
      "Accept": "application/json",
    },
    body: JSON.stringify({ query: ANILIST_VIEWER_QUERY }),
  });

  if (!response.ok) return null;
  const result = await response.json();
  const id = result?.data?.Viewer?.id;
  return Number.isSafeInteger(id) && id > 0 ? id : null;
}

function restHeaders(serviceRoleKey: string): HeadersInit {
  return {
    "apikey": serviceRoleKey,
    "Authorization": `Bearer ${serviceRoleKey}`,
    "Content-Type": "application/json",
    "Accept": "application/json",
  };
}

Deno.serve(async (request: Request) => {
  if (request.method === "OPTIONS") {
    return new Response("ok", { headers: CORS_HEADERS });
  }
  if (request.method !== "POST") {
    return json({ ok: false, error: "Method not allowed" }, 405);
  }

  try {
    const authorization = request.headers.get("Authorization") ?? "";
    const accessToken = authorization.startsWith("Bearer ")
      ? authorization.slice("Bearer ".length).trim()
      : "";
    if (!accessToken) {
      return json({ ok: false, error: "Connect your AniList account first" }, 401);
    }

    const userId = await resolveAniListUserId(accessToken);
    if (!userId) {
      return json({ ok: false, error: "AniList authentication failed. Please reconnect AniList." }, 401);
    }

    const bodyText = await request.text();
    if (new TextEncoder().encode(bodyText).byteLength > MAX_PAYLOAD_BYTES + 32 * 1024) {
      return json({ ok: false, error: "ReadY backup is too large" }, 413);
    }
    const body = JSON.parse(bodyText);
    const operation = body?.operation;

    const projectUrl = Deno.env.get("SUPABASE_URL");
    const serviceRoleKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
    if (!projectUrl || !serviceRoleKey) {
      return json({ ok: false, error: "ReadY cloud storage is not configured on the server" }, 503);
    }

    const tableUrl = new URL("/rest/v1/ready_user_cloud_backups", projectUrl);
    const headers = restHeaders(serviceRoleKey);

    if (operation === "pull") {
      tableUrl.searchParams.set("select", "payload,updated_at");
      tableUrl.searchParams.set("anilist_user_id", `eq.${userId}`);
      tableUrl.searchParams.set("limit", "1");
      const response = await fetch(tableUrl, { headers });
      if (!response.ok) {
        return json({ ok: false, error: "Could not read your ReadY cloud backup" }, 502);
      }
      const rows = await response.json();
      const row = Array.isArray(rows) ? rows[0] : null;
      if (!row) return json({ ok: true, found: false });
      return json({
        ok: true,
        found: true,
        payload: row.payload,
        updatedAtEpochMillis: Date.parse(row.updated_at) || 0,
      });
    }

    if (operation === "push") {
      const payload = body?.payload;
      if (!isRecord(payload) || payload.type !== "ready.cloud-settings" ||
          payload.version !== 1 || !isRecord(payload.settings) || !isRecord(payload.sources)) {
        return json({ ok: false, error: "Invalid ReadY settings backup" }, 400);
      }
      if (new TextEncoder().encode(JSON.stringify(payload)).byteLength > MAX_PAYLOAD_BYTES) {
        return json({ ok: false, error: "ReadY backup is too large" }, 413);
      }

      tableUrl.searchParams.set("on_conflict", "anilist_user_id");
      const response = await fetch(tableUrl, {
        method: "POST",
        headers: {
          ...restHeaders(serviceRoleKey),
          "Prefer": "resolution=merge-duplicates,return=representation",
        },
        body: JSON.stringify({
          anilist_user_id: userId,
          payload,
        }),
      });
      if (!response.ok) {
        return json({ ok: false, error: "Could not save your ReadY cloud backup" }, 502);
      }
      const rows = await response.json();
      const row = Array.isArray(rows) ? rows[0] : null;
      if (!row) return json({ ok: false, error: "ReadY cloud did not confirm the backup" }, 502);
      return json({
        ok: true,
        found: true,
        payload: row.payload,
        updatedAtEpochMillis: Date.parse(row.updated_at) || Date.now(),
      });
    }

    return json({ ok: false, error: "Unsupported operation" }, 400);
  } catch (_error) {
    // Never log the request body or AniList access token.
    return json({ ok: false, error: "ReadY cloud sync failed. Try again later." }, 500);
  }
});
