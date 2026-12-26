# Changelog

## [1.0.4] - 2026-12-26

### Fixed
- **Remote wipe** now runs exactly once each time you trigger it. In earlier versions a wipe could be ignored, or could repeat every time the app contacted the server.

### Changed
- `GuardResponse.wipeNonce` is now a `Long?` (was `Int?`). Update your code only if you read this field.

### Before you update
- If you triggered a remote wipe in the past and a phone ignored it, that phone runs the wipe **once** after your app updates to this version. The wipe clears the DevGuard data stored on the phone: saved license response, logs, and the user details set with `setDeviceUser`.

## [1.0.3] - 2026-11-26

### Added
- **Root / jailbreak policy** (`rootPolicy`): heartbeat-driven `warn` (default banner) or `block` (lock) when the device is compromised. Emulator blocking via project settings is unchanged.
- **User Journey** (`DevGuard.setUserLog`): optional compact UI-step trail for Developer Portal and Console. Uploaded on heartbeat only when the project plan includes User Journey.

## [1.0.2] - 2026-06-26

### Changed
- Kotlin/Java package namespace unified to **`uk.devguard.*`** (matches Maven groupId and Sonatype namespace).
- Android `namespace` in all modules updated to `uk.devguard` / `uk.devguard.core` / `uk.devguard.crash`.
- JNI bridge symbols updated to `Java_uk_devguard_core_NativeBridge_*` (required after package rename).

### Fixed
- `UnsatisfiedLinkError` on app launch when native methods still referenced `io.devguard` JNI names.
- Crash during first API sync when persisting the device token on physical devices.

### Migration from 1.0.1
- Replace `import io.devguard.*` with `import uk.devguard.*` throughout your app.

## [1.0.1] - 2026-06-26

### Fixed
- Native C/C++ linkage for Linux CI (JitPack) — `extern "C"` guards in `devguard_core.h`.

## [1.0.0] - 2026-06-26

### Added

- Initial public release of the native Android licensing SDK (`uk.devguard:android-sdk`).
- HMAC-signed verify, gzip secure tunnel, premium lock screen, heartbeat sync, and remote wipe.
- Built-in plugin crash telemetry and `statusUrl` domain validation for API overrides.
- Native security hardening via `devguard_core` JNI.
