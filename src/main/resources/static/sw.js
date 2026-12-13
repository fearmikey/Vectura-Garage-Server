// Vectura Garage Server service worker: shows reminder notifications sent with Web Push (RFC 8030/8291)
// and opens the matching page when one is clicked. It caches nothing.
"use strict";

self.addEventListener("install", () => self.skipWaiting());
self.addEventListener("activate", (event) => event.waitUntil(self.clients.claim()));

self.addEventListener("push", (event) => {
  let data = {};
  try {
    data = event.data ? event.data.json() : {};
  } catch (e) {
    data = { body: event.data ? event.data.text() : "" };
  }
  const title = data.title || "Vectura Garage Server";
  event.waitUntil(self.registration.showNotification(title, {
    body: data.body || "",
    icon: "/static/logo.png",
    badge: "/static/badge-96.png",
    tag: data.tag || "garage",
    renotify: true,
    data: { url: data.url || "/" },
  }));
});

self.addEventListener("notificationclick", (event) => {
  event.notification.close();
  // Only pages of this server: anything else falls back to the dashboard.
  let url = new URL("/", self.location.origin);
  try {
    const u = new URL((event.notification.data && event.notification.data.url) || "/", self.location.origin);
    if (u.origin === self.location.origin) url = u;
  } catch (e) { /* keep the dashboard */ }
  event.waitUntil((async () => {
    const windows = await self.clients.matchAll({ type: "window", includeUncontrolled: true });
    for (const w of windows) {
      if (w.url === url.href && "focus" in w) return w.focus();
    }
    return self.clients.openWindow(url.href);
  })());
});
