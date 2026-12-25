# TPot.G Android TV — Consolidated UX Stabilization & Interaction Engineering Report

- **Date:** 2026-12-26
- **Baseline commit:** `8613b44` (local branch `main`, **not pushed**, **no tag/release published**)
- **Device tested:** `TPotG-TV-Test` (`emulator-5554`, API 36, `1920x1080`, KVM, authenticated session preserved)

## 1. Confirmed Defects Found & Fixed

| Area | File | Root Cause / Defect | Fix Applied |
| :--- | :--- | :--- | :--- |
| Player D-pad consistency | `MpvNovaPlayerActivity.kt` | `MEDIA_PLAY_PAUSE`/`PLAY`/`PAUSE` and `DPAD_CENTER`/`ENTER` lacked `repeatCount > 0` guards (double-toggle on hold); `MEDIA_FAST_FORWARD`/`REWIND` always jumped `30s`; `OK` when hidden did not toggle play/pause; `BACK` did not cancel active seekbar tracking. | Added `repeatCount > 0` guards, unified `MEDIA_FAST_FORWARD`/`REWIND` to `10s` single press / `30s` on repeat, aligned `OK` when hidden to toggle play/pause + show controls, and canceled `isSeekBarTracking` on `BACK`. |
| Player D-pad consistency | `TvPlayerScreen.kt` | `MEDIA_REWIND`/`MEDIA_FAST_FORWARD` always jumped `10s` even on repeat. | Unified to `10s` single press / `30s` on repeat matching `MpvNovaPlayerActivity`. |
| Theme consistency | `TvPlayerScreen.kt` | Hardcoded `Color(0xFF0A1015)` subtitle preview box ignored active theme (`Onyx Dark` vs `Midnight Emerald`). | Replaced with `p.bgSurfaceAlt`. |
| Theme consistency | `TvSettingsContent.kt` | Hardcoded `Color(0xFFD4D4D8)` switch track fallback. | Replaced with `p.borderSubtle`. |
| Cinema card readability & focus spacing | `TvCinemaContent.kt` | Card metadata had only `2.dp` horizontal padding (title and `···` nearly touched focus ring) and used dim `p.textMuted` at 10-foot viewing distance. | Increased padding to `horizontal = 8.dp, vertical = 2.dp` and raised card metadata & `···` color to `p.textSecondary`. |
| Hero overlay polish | `TvCinemaContent.kt`, `TvCinemaScreen.kt` | Raw filename was duplicated verbatim below the pills, and playback summary exposed raw developer formatting (`24sp (#FFFFFF)`) in dim `p.textMuted`. | Deduplicated `video.filename` when matching `video.title`; formatted summary cleanly (`mpvNova · HW+ · Subtitles 24`); raised color to `p.textSecondary`. |
| Topic dock copy | `TvTopicSelectorPane.kt` | Displayed `"1 topics"` instead of `"1 topic"`. | Fixed singular/plural formatting. |

## 2. Real Remote-Only Verification (`TPotG-TV-Test`)

### Baseline vs After — 1,000 Safe D-pad Events Stress Test

| Metric | Baseline (`8613b44`) | After Fixes |
| :--- | :---: | :---: |
| Total safe D-pad events | `1,000` (`108.8s`) | **`1,000` (`78.6s`)** |
| `zero_focus_samples` | `1` (at event 800) | **`0`** |
| `multi_focus_samples` | `0` | **`0`** |
| `left_app_samples` | `0` | **`0`** |
| Crashes / ANRs | `0 / 0` | **`0 / 0`** |

### Critical Transition Check
- **Baseline `20x Grid → Hero → BACK → Grid`:** **`20 / 20` PASS** (exact bounds `[69,281][422,569]`).
- **Clean cold launch initial focus (`after_verify.xml`):** **`1` focused node** (`[805,37][941,107]`, Cinema header tab).
- **Topic dock focus (`after_cinema_card.png`):** **`1` crisp focus ring** on `All Topics`.

## 3. Visual Inspection Findings & Remaining Polish Notes

Independent read-only screenshot inspection (`baseline_cinema.png`, `baseline_hero.png`, `after_cinema_card.png`) confirmed:
- Single crisp focus ring on Cinema card, Hero `Play` button, and Topic dock item with no clipping.
- **Honest remaining limitations / deferred items:**
  1. `after_cinema_card.png` captured the `Tg_Upload` topic picker (`All Topics`) rather than the video card grid, so the new `8.dp` card padding was verified in code + compilation rather than side-by-side rendered pixels.
  2. Season metadata parsing (`S19` displayed as `S01E400` in some raw filenames) is a backend/parser issue intentionally left untouched to avoid risking unrelated library/DB changes.
  3. Header/toolbar outer margins (`~3–4%`) are slightly tighter than the strict `5%` TV overscan guideline, and unfocused header pills use subtle 1px outlines that lightly compete with focus rings.
  4. Physical MediaTek Android TV validation (`./android/scripts/physical_tv_validate.sh`) and `<5%` jank release measurement remain blocked pending connected hardware.

## 4. Regression & Build Verification

- Rust core (`tg_core_rust`): `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`, `cargo test --locked --lib` (`47/47`), `tg_core_common` (`1/1`) — **PASS**.
- Android TV & Phone JVM tests + `:tv-preview:compileKotlin` + `:app:assembleTvDebug` — **PASS** (0 errors).
- Release safety gate (`android/scripts/release_safety_gate.py`) and 4-ABI validator (`android/scripts/verify_apk_abis.py`) — preserved intact.
- Remote pushes / tags / version bumps: **none performed** (approval-gated).
