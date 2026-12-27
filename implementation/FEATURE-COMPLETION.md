# Feature Completion Summary (`TPot.G v17.0.0`)

| Feature | Before | After | Status |
| :--- | :--- | :--- | :--- |
| External VLC launch (Android Phone) | Omitted auth headers & `streamToken` (401) | Mirrors TV (`StreamAuthHeaders` + `?st=`) | **VERIFIED** |
| External VLC playback (Desktop/Web) | Silent Telethon fallback on Rust error | Fail-closed when `is_media_player and rust_allowed` | **VERIFIED** |
| Releases tab persistence | Lost on refresh / `?tab=releases` ignored | Restored from URL & `localStorage` | **VERIFIED** |
| Sniffer non-docked feed & filter | Hidden feed & dead `setCategoryFilter` | Live category pills, search & filtered list | **VERIFIED** |
| Queue worker resilience | `UploadFailedError` killed worker permanently | Caught inside `try/except`; worker continues | **VERIFIED** |
| Rust daemon lifecycle | Duplicate spawn & unbounded log & silent token rotate | Alive-pid guard, 10 MB rotation, fail-loud read error | **VERIFIED** |
| Backend connectivity probe | 1 transient error locked out UI | 3-failure hysteresis | **VERIFIED** |
| Socket event deduplication | Wholesale `clear()` at 4096 | FIFO eviction of oldest 512 | **VERIFIED** |
| Updater dirty-tree guard | Omitted `git status --porcelain` | Restored before `git pull --ff-only` | **VERIFIED** |
| Conventional SemVer bump | Minor-only | Full `major` / `minor` / `patch` | **VERIFIED** |
| TV "No Chats" decision | Confirmed active (`TvNavTab` = CINEMA, SETTINGS) | Preserved | **VERIFIED** |
| Playwright E2E (19 tests) | Deselected by `pytest.ini` | Pending live `:8088` environment | **BLOCKED_WITH_EVIDENCE** |
| Live VLC/Telegram benchmarks | Requires authorized session | Pending live environment | **BLOCKED_WITH_EVIDENCE** |
