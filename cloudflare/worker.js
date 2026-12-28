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

async function fetchCached(ctx, cacheKey, originUrl, headers, ttlSeconds) {
  const cache = caches.default;
  const key = new Request(cacheKey, { method: "GET" });
  const cached = await cache.match(key);
  if (cached) return cached;

  const upstream = await fetch(originUrl, {
    method: "GET",
    headers,
    redirect: "follow",
  });
  if (!upstream.ok) return upstream;

  const responseHeaders = new Headers(upstream.headers);
  responseHeaders.delete("Set-Cookie");
  responseHeaders.set("Cache-Control", `public, max-age=${ttlSeconds}`);
  responseHeaders.set("X-GripSense-Proxy", "cloudflare");
  const response = new Response(upstream.body, {
    status: upstream.status,
    statusText: upstream.statusText,
    headers: responseHeaders,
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
      const response = await fetchCached(
        ctx,
        `${url.origin}/latest.json`,
        UPSTREAM_LATEST,
        { Accept: "application/json", "User-Agent": UA },
        60,
      );
      if (!response.ok) {
        const errorHeaders = new Headers(response.headers);
        errorHeaders.set("Cache-Control", "no-store");
        return new Response(response.body, {
          status: response.status,
          statusText: response.statusText,
          headers: errorHeaders,
        });
      }
      return response;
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
      if (!/^[A-Za-z0-9._%+-]+\/[A-Za-z0-9._%+-]+$/.test(rest)) {
        return new Response("Bad download path", { status: 400 });
      }
      const originUrl = `${UPSTREAM_DOWNLOAD}${rest}`;
      const range = request.headers.get("Range");
      // Resume/range requests and HEAD bypass the cache and go straight to GitHub.
      if (range || request.method === "HEAD") {
        return fetch(originUrl, {
          method: request.method,
          headers: {
            "User-Agent": UA,
            ...(range ? { Range: range } : {}),
          },
          redirect: "follow",
        });
      }
      const ttlSeconds = rest.endsWith("/update.json") ? 60 : 3600;
      const response = await fetchCached(
        ctx,
        `${url.origin}${url.pathname}`,
        originUrl,
        { "User-Agent": UA },
        ttlSeconds,
      );
      if (!response.ok) {
        // Never let private-repository 404s turn into cached responses.
        const errorHeaders = new Headers(response.headers);
        errorHeaders.set("Cache-Control", "no-store");
        return new Response(response.body, {
          status: response.status,
          statusText: response.statusText,
          headers: errorHeaders,
        });
      }
      return response;
    }

    return Response.json(
      { ok: true, service: "gripsense-cloudflare-proxy" },
      { status: 404 },
    );
  },
};
