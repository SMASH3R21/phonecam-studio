const CACHE_NAME = "phonecam-pwa-v1";
const ASSETS = [
  "/assets/shared/tokens.css",
  "/assets/shared/protocol.js",
  "/assets/phone/phone.css",
  "/assets/phone/phone.js",
  "/assets/phone/icon.svg",
];

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches.open(CACHE_NAME).then((cache) => cache.addAll(ASSETS)).catch(() => undefined)
  );
  self.skipWaiting();
});

self.addEventListener("activate", (event) => {
  event.waitUntil(self.clients.claim());
});

self.addEventListener("fetch", (event) => {
  const url = new URL(event.request.url);
  if (url.pathname.startsWith("/ws/") || url.pathname.startsWith("/api/")) return;
  event.respondWith(
    fetch(event.request).catch(() => caches.match(event.request))
  );
});
