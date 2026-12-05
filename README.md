# Sans Patcher

A patcher app for the Quest, like LibLoader: pick any Unity APK + any
`.so`, and it outputs an installable APK that loads the `.so` at launch.
No root, no Termux, no Frida.

## How it works

The patch is LibLoader's method, proven by our own builds: a `<clinit>`
hook on `com.unity3d.player.UnityPlayerActivity` calls a static
`__libloader_init()` that calls `System.loadLibrary("<name>")` inside a
try/catch for `UnsatisfiedLinkError`. The `.so` is added as a standard
`lib/arm64-v8a/*.so` entry (STORED, 16 KB-aligned). The APK is re-signed
with the app's own self-signed key (generated once, kept in the
AndroidKeyStore). Package name and versionCode are never changed.

## Multiplayer / auth

No auth bypass exists in this app, because none is needed: Gorilla
Soccer never validates the signing cert and entitlement is by app ID,
not signature (proven in `~/workspace/gorilla-soccer/ANTI_CHEAT_HUNT.md`).
A re-signed patched APK authenticates and plays multiplayer exactly
like the original.

## Build

GitHub Actions (`.github/workflows/android.yml`) builds the debug APK
on every push to main. No repo is created here — the parent handles that.

## v1 limits

- Unity games only (`UnityPlayerActivity` must be present). Non-Unity
  APKs are refused with a plain message.
- arm64-v8a `.so` only.
- No ZIP64, no encrypted APK entries.
