# 08 — Live A/B Benchmarks (Lead Times 0s–5s)

## Status: `PENDING` (Awaiting Live Multi-Trial Run After Quota Reset)
- V2 post-patch baseline (`task-968`) is recorded in [04-BENCHMARKS-AND-COMPARISON.md](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v3/04-BENCHMARKS-AND-COMPARISON.md) and [raw-results.json](file:///home/nandha/Desktop/desktop/TG_TOOL/implementation/streaming-v3/raw-results.json).
- Cold foreign `DC=4` authorization overhead was measured at **`3,561.3–5,281.7 ms`**.
- **Pending:** Randomized multi-trial matrix comparing A (`none`), B (`low`), C (`medium`), D (`high`) across lead times `0s, 0.5s, 1s, 2s, 3s, 5s` on both Celebrity MasterChef (`DC=4`) and The Court (`DC=5`).
