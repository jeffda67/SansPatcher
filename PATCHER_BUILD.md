# Sans Patcher — build record

**App:** Sans Patcher, package `com.sans.patchloader`, minSdk 29, targetSdk 34.
**Scaffold:** `~/workspace/apk-patcher/` (app module + GitHub Actions workflow).
**Status:** engine fully verified on the VM (see below). CI build is the
remaining gate — the parent creates the repo and runs it. **On-device
patching, install, and multiplayer are UNTESTED** (no Android on this VM);
the user tests those on the Quest.

## What it is

A LibLoader-style patcher app for the Quest. Pick any Unity APK + any
`.so` and it outputs an installable APK that loads the `.so` at launch.
No root, no Termux, no Frida anywhere. One screen: [Pick APK], [Pick .so],
lib-name field (auto-filled from the `.so` filename), [PATCH], progress
log, [Install patched APK].

## The patch (LibLoader's method, proven by our own builds)

1. Load `classes.dex` (multidex: the dex containing
   `Lcom/unity3d/player/UnityPlayerActivity`). If no dex contains it, the
   engine refuses with **"not a Unity game"** and stops — no crash.
2. If `UnityPlayerActivity` has no `<clinit>`, create one; otherwise
   prepend the call. `<clinit>` calls static `__libloader_init()V`.
3. `__libloader_init()V` calls `System.loadLibrary("<name>")` wrapped in a
   try/catch for `UnsatisfiedLinkError` that returns silently — the same
   documented deviation as the GSMods / DeepSeek / Timescale LibLoader
   builds (a load failure must not crash the game at launch).
4. The `.so` is added as a standard `lib/arm64-v8a/<filename>.so` entry,
   STORED (not deflated), data offset 16 KB-aligned (what `zipalign -p 4`
   does for `.so` entries; matters on Android 11+).
5. Re-sign with apksig V1+V2+V3 using a key the app generates once on
   first run and keeps in the AndroidKeyStore (RSA 2048, self-signed,
   25-year validity — LibLoader's approach). Package name and versionCode
   are never changed.

The engine is pure Java (`PatchEngine.java`, `DexPatch.java`, `ZipIO.java`)
so it compiles and runs on the VM for verification; the app calls the same
code from Kotlin (`MainActivity.kt`, `KeystoreHelper.kt`). Zip handling is
streaming — a 1 GB APK is never held in memory.

## Auth / multiplayer — the fact

**No auth bypass is built, because none is needed and none exists to
add.** Gorilla Soccer never validates the signing cert and entitlement is
by app ID, not signature — proven in
`~/workspace/gorilla-soccer/ANTI_CHEAT_HUNT.md`. A re-signed patched APK
joins multiplayer exactly like the original. The patcher must simply NOT
break auth: it keeps the original package name and versionCode
byte-for-byte (GS has a server version gate on versionCode 452) and
re-signs with its own cert, exactly like LibLoader does.

## Engine verification (VM, 2026-12-05)

Input: `~/workspace/gorilla-soccer/GS_V452_resign.apk`
(md5 `6c749074efbdb56e9aa29bbe01d937a0`) +
`~/workspace/user/files/libiwannadevmygamebroplsworkkkkk.so`
(md5 `e99e1af8ba917e72625432ded451ca19`).
Output: `~/workspace/apk-patcher/vm-test/work/SansPatcher_Test.apk`
(**1,058,283,282 bytes, md5 `b89d3373d37f43035832a511e03e1778`,
sha256 `b581fd7ad7917ce979aa70501210509a80835d9678be856eb84e0f6c3068829e`**).

Same checks as the GSMods / DeepSeek / Timescale LibLoader builds — all PASS:

| Check | Result |
|---|---|
| dexdump: `<clinit>` → `__libloader_init()` → `loadLibrary("iwannadevmygamebroplsworkkkkk")`, try/catch `UnsatisfiedLinkError` | PASS — byte-identical shape to the proven builds |
| baksmali diff, patched dex vs original | ONLY `com/unity3d/player/UnityPlayerActivity.smali` differs (the two new methods, nothing else) |
| libil2cpp.so byte-identical | md5 `ed29d117123f8e480fa5678e74261bfa` |
| Payload `.so` byte-identical inside the APK | md5 `e99e1af8ba917e72625432ded451ca19` |
| Byte audit, whole APK | 125 → 126 entries. ADDED: payload `.so` + `META-INF/PATCHER.RSA/.SF`. REMOVED: original `META-INF/ERCIYUAN.RSA/.SF`. DIFFERING shared entries: only `classes.dex` + `META-INF/MANIFEST.MF` |
| `.so` entry | STORED, data offset 1058242560, mod 16384 = 0 (same offset as the GSMods build) |
| apksigner verify | Verifies, v3 scheme, 1 signer (same profile as the GSMods APK and the original under this apksigner) |
| zipalign -c -p 4 | OK |
| aapt badging | package `com.fengu.gorillasoccer`, versionCode `452`, versionName `13.6.2` |

**Negative test:** QuestLoader APK (`~/workspace/user/files/QuestLoader__2.apk`,
no `UnityPlayerActivity`) → clean refusal:
`PatchException: not a Unity game — no UnityPlayerActivity found in any dex`,
no output APK produced, no crash.

## App verification (VM, 2026-12-05)

- Engine Java compiles with `javac` (Temurin JDK 17) against the exact
  dependency jars the app uses.
- Kotlin UI (`MainActivity.kt`, `KeystoreHelper.kt`) compiles cleanly with
  kotlinc 2.0.20 against `android.jar` (API 34) + the bundled dexlib2 jar +
  guava + jsr305 + apksig + the compiled engine classes. Zero errors.
- **Full Gradle build could NOT run on this VM:** the Gradle daemon's
  client↔daemon socket channel is broken in this sandbox (daemon starts
  healthy and listens, but the client reads a garbage type tag 109 within
  9 ms and the daemon never logs an accepted connection; a raw Python
  loopback probe reaches the daemon fine). This is a VM environment quirk,
  not a build-script defect — GitHub Actions runners have a working
  loopback. CI is the gate for the full build.

## Dependencies — one trap, fixed

- **dexlib2 3.0.3 is NOT a published Maven artifact.** `org.smali:dexlib2:3.0.3`
  404s on Maven Central; the 3.0.3 jar only ships inside the Android SDK
  cmdline-tools tree, relocated to `com.android.tools.smali.dexlib2`.
  `org.smali:dexlib2:2.5.2` exists on Central but is the old `org.jf.dexlib2`
  package — NOT API-compatible with this engine. So the jar is bundled in
  the repo at `app/libs/smali-dexlib2-3.0.3.jar` (md5
  `01764b40906bb60e1ac6ac51ec40218f`, copied from the SDK tree) and declared
  with `files("libs/smali-dexlib2-3.0.3.jar")`. Do not "fix" it to a Maven
  coordinate without rewriting `DexPatch.java`.
- dexlib2's runtime deps are declared explicitly: guava
  (`com.google.guava:guava:32.1.2-android`) + jsr305
  (`com.google.code.findbugs:jsr305:3.0.2`). Verified the dexlib2 jar only
  references `com/google/*`, `javax/annotation/*`, and its own packages.
- apksig (`com.android.tools.build:apksig:8.5.2`, Google Maven) — POM
  verified, zero dependencies, self-contained.
- AGP 8.5.2 + Kotlin plugin 2.0.20 — POMs verified on Google Maven /
  Maven Central (both 200).

## Usage (on the Quest)

1. Install Sans Patcher (debug APK from the CI artifact).
2. Pick the game APK, pick the `.so`. The lib name fills itself in.
3. Tap PATCH. Wait — a 1 GB APK takes a while on-device.
4. The output lands in Downloads as `<apk>_patched.apk`. Tap Install.
5. **Uninstall the original game first** — Android refuses to install over
   a differently-signed same-package APK.
6. If the installer is blocked, the app sends you to Settings to allow
   "install unknown apps" for Sans Patcher, then tap Install again.

## v1 limits

- Unity games only (`UnityPlayerActivity` present). Non-Unity APKs get the
  plain "not a Unity game" message.
- arm64-v8a `.so` only (GS is arm64-only).
- No ZIP64, no encrypted APK entries.
- The output APK is signed with the app's own key (generated once, kept in
  the AndroidKeyStore) — a different key per device, which is fine: the
  game never validates the cert.

## What is UNTESTED

- The GitHub Actions CI build (green build = the deliverable). The parent
  creates the repo and runs it.
- On-device patching (speed on a 1 GB APK, memory), install, launch, and
  multiplayer on the Quest. The user tests it.
- Whether the app's keystore generation works on the Quest's AndroidKeyStore
  (standard API, but unproven on-device).

## Files

- `app/src/main/java/com/sans/patchloader/PatchEngine.java` — orchestration + apksig signing + JVM `main` (VM testing)
- `app/src/main/java/com/sans/patchloader/DexPatch.java` — programmatic dex edit (dexlib2)
- `app/src/main/java/com/sans/patchloader/ZipIO.java` — streaming zip reader/writer, 4-byte / 16 KB alignment
- `app/src/main/java/com/sans/patchloader/MainActivity.kt` — one-screen UI + patch flow + install
- `app/src/main/java/com/sans/patchloader/KeystoreHelper.kt` — AndroidKeyStore RSA key, generated once
- `app/libs/smali-dexlib2-3.0.3.jar` — bundled dexlib2 (see Dependencies)
- `.github/workflows/android.yml` — builds the debug APK on push to main
- `vm-test/` — VM verification harness (gitignored): compiled engine classes,
  test keystore, the verified test APK, baksmali diff outputs

## Delivery (2026-12-04 ~20:54 EST)

- Repo: https://github.com/jeffda67/SansPatcher (public, sans chose jeffda67).
- Text files pushed via connector push-files, commit e8473363 (provider auto-added an empty "Initial commit" 24e2b87f first).
- .github/workflows/android.yml + gradle-wrapper.jar + app/libs/smali-dexlib2-3.0.3.jar added via browser web UI (connector cannot push workflows/ or binaries). app/libs/.gitkeep added to create the dir.
- CI run #4 GREEN 2026-12-04 ~20:53 EST (1m 22s). Runs #1–3 failed only because they ran before the jars landed.
- APK: SansPatcher-debug.apk, 6,475,254 bytes, md5 a39b7be907aa99df00767189523a6114, package com.sans.patchloader v1.0, minSdk 29 / targetSdk 34, debug-signed. Delivered via https://buzzheavier.com/lmv76hqiqfhu (expires 2026-12-09).
- On-device test pending: install, patch a Unity APK + .so, install patched APK, launch, multiplayer.

## v1.1 — OOM crash fix (2026-12-04 ~21:10 EST)

**The crash:** sans ran v1.0 on the Quest; the app died when patching was
almost done (or done). Root cause, proven from the code + the GS APK's zip
structure — two whole-file-in-memory bombs:

1. `PatchEngine.md5()` / `sha256()` used `Files.readAllBytes()` on the
   finished ~1.06 GB output APK, twice in a row. A 1 GB `byte[]` blows the
   app heap even with `largeHeap`. This runs AFTER patch + sign complete —
   exactly the "almost done" timing. The signed `patched.apk` was already
   written to the app's cache (`cache/patch/patched.apk`) before the crash.
2. Data-descriptor entries (54 of 125 in the GS APK, including
   libil2cpp.so at 115 MB) were read whole + deflated whole in RAM during
   the zip rewrite — same OOM shape mid-patch.

And the crash was silent: `doPatch` caught `Exception` only, and
`OutOfMemoryError` is an `Error`, so it escaped the catch and killed the
app with no message.

**Fix (v1.1):**
- `md5`/`sha256` → streaming `DigestInputStream`, 64 KB buffer.
- Data-descriptor branch → new `ZipIO.deflateEntryToFile()`: streams the
  entry through CRC + Deflater into a temp file in workDir, then streams
  the temp file into the writer. No whole-entry buffer anywhere.
- `MainActivity.doPatch` catches `Throwable`, so any future failure lands
  in the log instead of crashing the app.
- versionCode 1 → 2, versionName 1.0 → 1.1.

**VM verification (2026-12-04 ~21:10 EST, Temurin JDK 17.0.21.1):**
engine + Kotlin UI compile clean; full GS APK patch run under `-Xmx256m`
(phone-sized heap) → PATCH OK, output 1,058,283,282 bytes, md5
0aedb8538f56500ea18421e089684d02. apksigner verifies, zipalign OK, badging
com.fengu.gorillasoccer 452/13.6.2, 126 entries, payload .so STORED at
offset 1058242560 (mod 16384 = 0), byte-identical, libil2cpp
byte-identical, `__libloader_init` present in classes.dex (3 refs).

**Recovery for the v1.0 run:** the finished patched APK may already be in
the app's cache — with root:
`su -c "cp /data/data/com.sans.patchloader/cache/patch/patched.apk /sdcard/Download/"`

## v1.1 delivery (2026-12-04 ~21:21 EST)

- CI run #5 GREEN (commit 8be1e3a6). Artifact SansPatcher-debug, sha256
  0b7981cb1e396c06f4ab1adaab5b8b84de08ebc07abe0949c77384bff584a345.
- APK: SansPatcher-debug-v11.apk, 6,477,266 bytes, md5
  318351b380be370486d434cafc1f0877, package com.sans.patchloader,
  versionCode 2 / versionName 1.1, debug-signed.
- Delivered via https://buzzheavier.com/vzvi9qsqy9ml (expires 2026-12-09).
- On-device test of v1.1 pending: install over v1.0, patch the 1 GB GS APK
  + a .so, install patched APK, launch, multiplayer.

## v1.2 — install button crash fix (2026-12-04 ~21:29 EST)

**The crash:** sans patched fine with v1.1, then tapped "Install patched
APK" and the app died instantly — nothing opened. The v1.1 path handed
the patched APK to the system installer as an ACTION_VIEW intent with a
MediaStore `content://` URI; the `startActivity` itself threw on the
Quest (the Quest installer does not resolve that URI the way stock
Android does), uncaught, instant crash on tap.

**Fix (v1.2):** install goes through a `PackageInstaller` session
instead — the APK streams into the session in 64 KB chunks from the
MediaStore URI, no URI is ever handed to another app, and the system
still shows its normal install confirmation (via `InstallStatusReceiver`,
which also reports success/failure with a toast). If session creation
itself throws, it falls back to the old VIEW intent, now wrapped so a
refusal lands in the log instead of crashing. Manifest gains
`REQUEST_INSTALL_PACKAGES` + the receiver. versionCode 3, versionName 1.2.

**VM verification:** Kotlin UI (MainActivity + KeystoreHelper +
InstallStatusReceiver) compiles clean with kotlinc 2.0.20 (one deprecation
warning only: `getParcelableExtra(String)` — kept deliberately, the
typed overload needs API 33+ and minSdk is 29). PackageInstaller
session flow cannot run on the JVM; CI + on-device test are the gate.
