# My Admission War — Ultra-Fast Offline-First Android App (v2.0.0)

Lightweight (~42 KB), instant-load Android app (`minSdkVersion 26` / Android 8.0–14, including Android 10) for [My Admission War](https://trewqchern.github.io/).

## What's New in v2.0.0
- **Instant-Load Cache-First + SWR Engine:** 8 MB in-memory RAM `LruCache` + disk cache serves cached study apps, Tailwind CDN, JSON data, and Google Fonts `.woff2` binaries in `<5 ms` even while online, while silently revalidating ETags in the background.
- **Removed Blocking `fsync()` & Throttled Auto-Sync:** 6-thread parallel sync with 15-minute auto-sync throttle so reopening the app is instantaneous and easy on battery/flash.
- **Quick App Switcher (`Title ▾`):** Tap the top bar title from any study app to jump directly to any other Admission War app or custom link without going back to Home.
- **Fullscreen Study Mode (`⛶`):** Distraction-free immersive fullscreen mode with a subtle floating exit pill.
- **Keep Screen Awake (`⋮` menu):** Prevents the screen from dimming or locking during long MCQ sprints and timed mock tests (enabled by default).
- **Native File Picker (`onShowFileChooser`):** Enables JSON backup restore (`<input type="file">`) inside study apps.
- **Universal Link Support + Cloudflare KV Sync:** Automatically discovers and caches any `https://` link added to `CORE_PROJECTS` or `+ Add Link`, while passing `/api/*` Cloudflare KV sync calls straight through online.
