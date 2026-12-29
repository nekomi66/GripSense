// GripSense GitHub reverse proxy for Cloudflare Workers.
// Routes: /dl, /health, /latest.json, /announcements.json, /download/<tag>/<asset>
// Fixed upstream only: this is not an open proxy and needs no GitHub token.
const OWNER = "nekomi66";
const REPO = "GripSense";
const BRANCH = "main";
const UA = "GripSense-Cloudflare-Proxy/1.0";
const UPSTREAM_LATEST =
  `https://github.com/${OWNER}/${REPO}/releases/latest/download/update.json`;
const UPSTREAM_ANNOUNCEMENTS =
  `https://raw.githubusercontent.com/${OWNER}/${REPO}/${BRANCH}/announcements.json`;
const UPSTREAM_DOWNLOAD =
  `https://github.com/${OWNER}/${REPO}/releases/download/`;
const TAG_RE = /^v[0-9A-Za-z._+-]+$/;
const APK_RE = /^GripSense-[0-9A-Za-z._+-]+\.apk$/;

function sanitizeResponse(upstream, extraHeaders = {}) {
  const headers = new Headers(upstream.headers);
  headers.delete("Set-Cookie");
  for (const [k, v] of Object.entries(extraHeaders)) {
    headers.set(k, v);
  }
  if (!upstream.ok) {
    headers.set("Cache-Control", "no-store");
  }
  return new Response(upstream.body, {
    status: upstream.status,
    statusText: upstream.statusText,
    headers,
  });
}

function badGatewayResponse() {
  return Response.json(
    { ok: false, error: "Bad Gateway" },
    { status: 502, headers: { "Cache-Control": "no-store" } },
  );
}

async function fetchCached(ctx, cacheKey, originUrl, headers, ttlSeconds) {
  const cache = caches.default;
  const key = new Request(cacheKey, { method: "GET" });
  const cached = await cache.match(key);
  if (cached) return cached;

  let upstream;
  try {
    upstream = await fetch(originUrl, {
      method: "GET",
      headers,
      redirect: "follow",
    });
  } catch {
    return badGatewayResponse();
  }
  if (!upstream.ok) {
    return sanitizeResponse(upstream);
  }

  const response = sanitizeResponse(upstream, {
    "Cache-Control": `public, max-age=${ttlSeconds}`,
    "X-GripSense-Proxy": "cloudflare",
  });
  ctx.waitUntil(cache.put(key, response.clone()));
  return response;
}

async function resolveLatestRelease(ctx, origin) {
  const metaResponse = await fetchCached(
    ctx,
    `${origin}/latest.json`,
    UPSTREAM_LATEST,
    { Accept: "application/json", "User-Agent": UA },
    60,
  );
  if (!metaResponse.ok) return null;
  const meta = await metaResponse.json().catch(() => null);
  const tag = String(meta?.tag || "");
  const apk = String(meta?.apk || "");
  if (!TAG_RE.test(tag) || !APK_RE.test(apk)) return null;
  return {
    tag,
    apk,
    version: String(meta?.versionName || tag),
  };
}

// Stable latest-version download endpoint. It resolves current release metadata
// and streams the APK through Cloudflare using the same edge cache as /download.
async function handleLatestDownload(request, url, ctx) {
  const release = await resolveLatestRelease(ctx, url.origin);
  if (!release) {
    return Response.json(
      { ok: false, error: "No published release" },
      { status: 404, headers: { "Cache-Control": "no-store" } },
    );
  }
  const originUrl = `${UPSTREAM_DOWNLOAD}${release.tag}/${release.apk}`;
  const range = request.headers.get("Range");

  // Resume/range requests and HEAD go straight upstream.
  if (range || request.method === "HEAD") {
    let upstream;
    try {
      upstream = await fetch(originUrl, {
        method: request.method,
        headers: {
          "User-Agent": UA,
          ...(range ? { Range: range } : {}),
        },
        redirect: "follow",
      });
    } catch {
      return badGatewayResponse();
    }
    if (!upstream.ok && upstream.status !== 206) {
      return sanitizeResponse(upstream);
    }
    const response = sanitizeResponse(upstream, {
      "Content-Disposition": `attachment; filename="${release.apk}"`,
      "Cache-Control": "public, max-age=300",
      "X-Content-Type-Options": "nosniff",
      "X-GripSense-Version": release.version,
      "X-GripSense-Tag": release.tag,
    });
    return new Response(request.method === "HEAD" ? null : response.body, {
      status: response.status,
      statusText: response.statusText,
      headers: response.headers,
    });
  }

  const cached = await fetchCached(
    ctx,
    `${url.origin}/download/${release.tag}/${release.apk}`,
    originUrl,
    { "User-Agent": UA },
    3600,
  );
  if (!cached.ok) return sanitizeResponse(cached);
  const headers = new Headers(cached.headers);
  headers.set("Content-Disposition", `attachment; filename="${release.apk}"`);
  headers.set("Cache-Control", "public, max-age=300");
  headers.set("X-Content-Type-Options", "nosniff");
  headers.set("X-GripSense-Version", release.version);
  headers.set("X-GripSense-Tag", release.tag);
  if (!headers.has("content-type")) {
    headers.set("content-type", "application/vnd.android.package-archive");
  }
  if (!headers.has("accept-ranges")) headers.set("accept-ranges", "bytes");
  return new Response(cached.body, {
    status: cached.status,
    statusText: cached.statusText,
    headers,
  });
}

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    if (request.method !== "GET" && request.method !== "HEAD") {
      return new Response("Method Not Allowed", { status: 405 });
    }

    if (url.pathname === "/" || url.pathname === "") {
      return Response.redirect(
        `https://github.com/${OWNER}/${REPO}#readme`,
        302,
      );
    }

    if (url.pathname === "/health") {
      return Response.json({
        ok: true,
        service: "gripsense-cloudflare-proxy",
        repo: `${OWNER}/${REPO}`,
        endpoints: ["/dl", "/latest.json", "/announcements.json", "/download/<tag>/<asset>"],
        time: new Date().toISOString(),
      });
    }

    if (url.pathname === "/dl" || url.pathname === "/dl/") {
      return handleLatestDownload(request, url, ctx);
    }

    if (url.pathname === "/latest.json" || url.pathname === "/update.json") {
      return fetchCached(
        ctx,
        `${url.origin}/latest.json`,
        UPSTREAM_LATEST,
        { Accept: "application/json", "User-Agent": UA },
        60,
      );
    }

    if (url.pathname === "/announcements.json" || url.pathname === "/announcements") {
      return fetchCached(
        ctx,
        `${url.origin}/announcements.json`,
        UPSTREAM_ANNOUNCEMENTS,
        { Accept: "application/json", "User-Agent": UA },
        300,
      );
    }

    if (url.pathname.startsWith("/download/")) {
      const rest = url.pathname.slice("/download/".length);
      const segments = rest.split("/");
      const safeSegment = /^[A-Za-z0-9._+-]+$/;
      if (
        segments.length !== 2 ||
        !safeSegment.test(segments[0]) ||
        !safeSegment.test(segments[1]) ||
        segments[0] === "." ||
        segments[0] === ".." ||
        segments[1] === "." ||
        segments[1] === ".." ||
        !(segments[1] === "update.json" || segments[1].toLowerCase().endsWith(".apk"))
      ) {
        return new Response("Bad download path", {
          status: 400,
          headers: { "Cache-Control": "no-store" },
        });
      }
      const [tag, asset] = segments;
      const originUrl = `${UPSTREAM_DOWNLOAD}${tag}/${asset}`;
      const range = request.headers.get("Range");
      // Resume/range requests and HEAD bypass the cache and go straight to GitHub.
      if (range || request.method === "HEAD") {
        let upstream;
        try {
          upstream = await fetch(originUrl, {
            method: request.method,
            headers: {
              "User-Agent": UA,
              ...(range ? { Range: range } : {}),
            },
            redirect: "follow",
          });
        } catch {
          return badGatewayResponse();
        }
        return sanitizeResponse(upstream);
      }
      const ttlSeconds = asset === "update.json" ? 60 : 3600;
      return fetchCached(
        ctx,
        `${url.origin}${url.pathname}`,
        originUrl,
        { "User-Agent": UA },
        ttlSeconds,
      );
    }

    return Response.json(
      { ok: false, service: "gripsense-cloudflare-proxy" },
      { status: 404, headers: { "Cache-Control": "no-store" } },
    );
  },
};
