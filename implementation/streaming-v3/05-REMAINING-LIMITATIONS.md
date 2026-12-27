# 05 — Streaming V3 Remaining Limitations

1. **Foreign-DC Cross-Region RTT:** Single-account wire latency on `DC=4` remains bounded by Telegram's network path (`380.9–3,511.6 ms` measured in `task-968`). Predictive `confidence=medium` pre-auth removes the `3.5–5.3s` auth handshake from Play click, not the underlying chunk transfer RTT.
2. **Unexecuted Long-Duration Live Tests:** 30-minute continuous soak per workload, concurrent background download interference, isolated packet-loss simulation, and 10-trial cold-vs-preauthed live A/B comparison for `confidence=medium` were not executed in this session.
3. **Frontend / Android TV UI Trigger Wiring:** Calling `POST /api/media/prewarm/{chat_id}/{message_id}?confidence=medium` from movie-details open / sustained TV focus is ready on the backend contract and should be wired in a follow-up UI pass once live measurement confirms the gain.
