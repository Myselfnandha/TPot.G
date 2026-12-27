# 07 — Prewarm Correctness Verification

## Status: `VERIFIED`
- Dedicated unit tests: [backend/tests/test_prewarm_confidence.py](file:///home/nandha/Desktop/desktop/TG_TOOL/backend/tests/test_prewarm_confidence.py):
  - `test_prewarm_low_confidence_no_rpcs_or_media_bytes`: confirms `0` DC auth RPCs and `0` media byte fetches.
  - `test_prewarm_medium_confidence_auths_dc_only_zero_media_bytes`: confirms single `ensure_dc_authed(4, account_idx=0, tenant_id=None)` and `0` head/tail media fetches.
  - `test_prewarm_high_confidence_schedules_auth_and_head`: confirms DC auth + bounded head prewarm.
- Existing `rust_core` singleflight `DcAuthState` and `clear_authed_dc()` keep authorization scoped per `(tenant_id, account_idx, dc_id)` with zero cross-user or cross-account sharing.
- Endpoint enforces `Depends(verify_auth)` and `_resolve_streaming_client(..., enforce_mt_guard=True)`.
