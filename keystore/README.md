# Signing key

Every CamRaw APK is signed with one key (since 2026-12-01). Android only installs an update over the app if it is
signed with the same key, so builds must keep using it; a new key means uninstalling the app (and losing its data) first.

The key is **not in git**. To build an APK that installs over yours, put your copy here as
`keystore/camraw-debug.keystore` (git-ignored). Without it, the build signs with `~/.android/debug.keystore`.

- Store / key password: `android`, alias `androiddebugkey` (Android's standard debug-key values).
- Certificate SHA-256: `FD:FB:48:E5:00:08:F1:9F:F1:AC:32:2E:55:49:F0:DB:81:0A:38:25:24:DA:AD:21:A0:4A:4C:E3:03:35:9C:BA`

Check an APK: `apksigner verify --print-certs <apk>` must show the SHA-256 above.
