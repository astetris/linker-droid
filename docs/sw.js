const CACHE_NAME = 'linkerdroid-web-v1.2';
const ASSETS = ['./', './index.html', './app.js', './manifest.json', './icon.svg'];
self.addEventListener('install', (e) => {
  e.waitUntil(caches.open(CACHE_NAME).then((c) => c.addAll(ASSETS)));
  self.skipWaiting();
});
self.addEventListener('activate', (e) => {
  e.waitUntil(caches.keys().then((ks) => Promise.all(ks.filter((k) => k !== CACHE_NAME).map((k) => caches.delete(k)))));
  self.clients.claim();
});
self.addEventListener('fetch', (e) => {
  if (e.request.method !== 'GET') return;
  if (new URL(e.request.url).origin !== location.origin) return;
  e.respondWith(
    fetch(e.request).then((res) => {
      const c = res.clone();
      caches.open(CACHE_NAME).then((cache) => cache.put(e.request, c));
      return res;
    }).catch(() => caches.match(e.request))
  );
});
