# My Admission War — Offline-First Android App (v1.2.0)

Lightweight, fast Android app (`minSdkVersion 26` / Android 8.0–14, including Android 10) for [My Admission War](https://trewqchern.github.io/).

## Features (v1.2.0)
- **Universal Link Support:** Automatically discovers and caches **any** `https://` site added to `CORE_PROJECTS` or via the **+ Add Link** button (synced via `AdmissionWarApp` JS bridge + `localStorage`), keeping added domains inside the app WebView and resolving both relative and CDN static assets for full offline use.
- **Cloudflare KV Phone Sync:** Pairs seamlessly with the My Admission War hub's Cloudflare KV phone sync (`01339129852` default) so custom links, pinned apps, exam targets, and War Log sync across phone and PC while `/api/*` endpoints pass through live online.
- **Race-Free Offline Engine:** Per-file locking, atomic writes, safe in-memory cache reads, gzip decompression, native Chromium loading when online (1.5s delayed background auto-sync), and an error/retry overlay.
- **Tactical Dark UI:** Compact 46dp top bar (`←`, `→`, `⌂`, online/offline indicator, `Sync` button — long-press `Sync` to clear cache).
