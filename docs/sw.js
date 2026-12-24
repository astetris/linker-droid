const CACHE_NAME = 'linkerdroid-web-v1.6.5-fix2';
self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (e) => {
  e.waitUntil(
    caches.keys().then((ks) => Promise.all(ks.filter((k) => k !== CACHE_NAME).map((k) => caches.delete(k))))
  );
  self.clients.claim();
});
self.addEventListener('fetch', (e) => {
  if (e.request.method !== 'GET') return;
  if (new URL(e.request.url).origin !== location.origin) return;
  e.respondWith(
    fetch(e.request, { cache: 'no-store' }).then((res) => {
      if (res && res.ok) {
        const c = res.clone();
        caches.open(CACHE_NAME).then((cache) => cache.put(e.request, c)).catch(() => {});
      }
      return res;
    }).catch(() => caches.match(e.request))
  );
});
