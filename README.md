# ClipSync

Android app (`dev.fire17.clipsync`) that sends the phone's clipboard and new screenshots to the Mac
over **CC Voice Sync** — the same iroh link the CCVoice keyboard uses — with **no keyboard required**.
The Mac side (`ccvoice-sync`) is unchanged.

- **Clipboard**: a Shizuku UserService (shell uid 2000) registers an `IOnPrimaryClipChangedListener`
  as `com.android.shell`, so copies are seen in the background (Android 10+ blocks normal apps).
  Text goes out as `{"t":"clip"}`, images as `{"type":"clip_img"}`. Sensitive clips
  (`EXTRA_IS_SENSITIVE`) are skipped. Dedup is by hash, exactly like the keyboard.
- **Screenshots**: MediaStore observer (the keyboard's ShotWatch logic), `READ_MEDIA_IMAGES`.
- **Mac → phone**: optional (default on); applied clips are recorded as already-synced so they never echo back.
- **Link**: iroh 1.1.0, ALPN `ccvoice-sync/1`, length-prefixed JSON, QR pairing with HMAC proof,
  15 s ping/pong both ways, 45 s watchdog, reconnect backoff. Spec: `../notes/ccvoice-protocol.md`.

**Safety**: the Shizuku service has only read-only verbs (listen, read the current clip's text, read the
current clip's URI). There is no shell/exec method, no clipboard write from the shell side, and no
arbitrary file read.

**Pairing** re-pins the Mac to this app. The Mac allows exactly one phone, so the CCVoice keyboard's sync
is then rejected until it is re-paired.

## Build

```
./gradlew :clipsync:testDebugUnitTest            # JVM unit tests
./gradlew :clipsync:assembleRelease              # needs CLIPSYNC_KS_PATH/_KS_PASS/_KEY_ALIAS/_KEY_PASS in env
```

CI: `.github/workflows/build.yml` (signed APK only) and `test.yml` (unit tests + lint, non-blocking).
Secrets: `CLIPSYNC_KS_B64`, `CLIPSYNC_KS_PASS`, `CLIPSYNC_KEY_ALIAS`, `CLIPSYNC_KEY_PASS`.
The Gradle module is named `clipsync`, not `app`, on purpose (a local auto-ship watcher matches `*/app/build/outputs`).

## Attribution

- Wire protocol and the link/screenshot logic follow the CCVoice keyboard (fire17, same author).
- The Shizuku client pattern follows fire17's assistlaunch.
- The background-clipboard mechanism (shell uid + `com.android.shell` + `IClipboard` listener) is the
  approach used by [scrcpy](https://github.com/Genymobile/scrcpy) (Apache-2.0) and
  [QDuoDroid](https://github.com/XueshiQiao/QDuoDroid) (GPL-3.0). **No code was copied from either**;
  the per-API signature handling here (`ArgFill.kt`) is an independent implementation.
- Libraries: iroh (Apache-2.0/MIT), Shizuku API (MIT), ZXing (Apache-2.0), kotlinx.coroutines (Apache-2.0).
