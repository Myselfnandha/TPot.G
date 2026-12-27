# Android TV Audit

- **Entry Shell**: `android/app/src/main/java/com/tgpowersuite/app/tv/ui/TvAppShell.kt`
- **Screens Referenced by Shell**: `TvCinemaScreen`, `TvSettingsScreen`, `TvAuthGateScreen`, `TvPlayerScreen`

## Verified Product Decision Compliance
- **No Chats destination on TV**: Confirmed in `TvAppShell.kt` — navigation imports and routes exclude Chats.
- **Finding F-007 (P3 LOW)**: `TvChatsScreen.kt` (line 28) and `TvDashboardScreen.kt` (line 21) remain in `android/app/src/main/java/com/tgpowersuite/app/tv/ui/screens/` with **zero references** anywhere else in `android/app/src/`. They are orphaned dead-code candidates safe to review and remove.

## Note on Unverified Runtime Checks
- Live Android TV emulator D-pad focus, rendering, and Gradle APK build checks were not re-run in this audit pass.
