# 06 — Streaming V3 UI Integration

## Status: `VERIFIED` (Client Module) / `PENDING` (View & Android Wiring)
- Created standalone, zero-WIP-conflict frontend client: [frontend/src/services/prewarm.ts](file:///home/nandha/Desktop/desktop/TG_TOOL/frontend/src/services/prewarm.ts).
  - Supports `low | medium | high | critical`.
  - Uses authenticated `POST /api/media/prewarm/{chat_id}/{message_id}?confidence=...`.
  - Debouncing (`250ms` default; `0ms` for `critical`).
  - Deduplication with `30s` TTL + bounded `128`-entry map.
  - Latest-selection-wins `AbortController` cancellation (`cancelPendingPrewarm()`).
  - Suspends non-critical prewarm when `document.hidden === true`.
  - `low` never issues a network request.
- `frontend/src/services/api.ts` was intentionally left untouched (external WIP).
- **Pending:** Wire `schedulePrewarm(..., 'medium')` into movie details / episode select / Continue Watching / Android TV sustained focus.
