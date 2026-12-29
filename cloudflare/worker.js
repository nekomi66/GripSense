// GripSense GitHub reverse proxy for Cloudflare Workers.
// Routes: /health, /latest.json, /announcements.json, /download/<tag>/<asset>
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
        endpoints: ["/latest.json", "/announcements.json", "/download/<tag>/<asset>"],
        time: new Date().toISOString(),
      });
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
