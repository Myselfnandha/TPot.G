# Product & Cross-Platform Feature Matrix (`TPot.G v17.0.0`)

| Feature | Web | Desktop | Phone | Tablet | TV | Backend | Desktop Rust | Android Rust | Status | Evidence |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :--- | :--- |
| Telegram QR / Phone Auth | Yes | Yes | Yes | Yes | Yes | Yes | N/A | Yes | **VERIFIED** | Static + tests |
| Multi-Account Pooling | Yes | Yes | Partial | Partial | Partial | Yes | Yes | Yes | **PARTIAL** | F-027 (dual rate limiters) |
| Cinema Library & Resume | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | **VERIFIED** | Static + pytest |
| Built-in Video Player | Yes | Yes | Yes | Yes | Yes (Exo+mpv) | Yes | Yes | Yes | **VERIFIED** | Gradle + static |
| External VLC Launch | Yes (loopback) | Yes | **BROKEN (F-009)** | **BROKEN (F-009)** | Yes | Yes | Yes (F-010 fallback) | Yes | **PARTIAL / BROKEN** | F-009, F-010 |
| Releases Tab Persistence | **BROKEN (F-016)** | **BROKEN (F-016)** | N/A | N/A | N/A | Yes | N/A | N/A | **BROKEN** | F-016 |
| Sniffer Feed (Non-Docked) | **BROKEN (F-017)** | **BROKEN (F-017)** | N/A | N/A | N/A | Yes | N/A | N/A | **BROKEN** | F-017 |
| Upload Queue & Night Mode | Yes | Yes | No | No | No | **BUG (F-013)** | Yes | Yes | **PARTIAL** | F-013 |
| TV "No Chats" Decision | N/A | N/A | Yes (Dock) | Yes (Dock) | **Removed** | Yes | N/A | N/A | **VERIFIED (F-007 dead files)** | Static |
| Scoped LAN Device Pairing | Yes | Yes | Yes | Yes | Yes | Yes | N/A | N/A | **VERIFIED** | Static + tests |
| Source Git Self-Updater | Yes | Yes | APK | APK | APK | **BUG (F-018)** | N/A | N/A | **BROKEN (dirty guard)** | F-018 (E3) |
| Optional Telemetry Worker | Yes | Yes | Opt-out (default on) | Opt-out (default on) | Opt-out (default on) | Yes | N/A | N/A | **VERIFIED** | Static |
