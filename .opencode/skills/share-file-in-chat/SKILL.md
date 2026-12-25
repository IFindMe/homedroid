---
name: Share file in chat
description: Share a local file (APK, image, log, screenshot) with the user in the OpenCode chat — copy it into the session temp folder and link it by absolute path. Use when the user asks to send, show, or attach a file in chat.
---

# Share a file in chat

There is **no upload/attach tool** for arbitrary files. The Android client
renders a local file as a downloadable doc/media chip when the assistant's
message contains a **markdown link whose target is an absolute path to a file
in the session temp folder**. That is the whole mechanism — do not go hunting
for an upload API.

## Recipe

1. Build or locate the file first (e.g. `./gradlew assembleRelease`).
2. Copy it into the session temp folder:

   ```sh
   cp <built-file> /tmp/opencode/<descriptive-name>.<ext>
   ```

   Confirm the session tmp dir if unsure (the server reports it):

   ```sh
   opencode api get /api/info   # -> "paths": {"tmp": "/tmp/opencode"}
   ```

   The tmp dir is pre-created and approved for external access; prefer it over
   generic `/tmp`.
3. Verify the copy (size, and a short hash prefix if the file matters):

   ```sh
   ls -la /tmp/opencode/<name>
   sha256sum /tmp/opencode/<name> | cut -c1-32
   ```
4. Reply with a markdown link using the **absolute path** in angle brackets:

   ```markdown
   **[homedroid-2.0.2-arm64-v8a.apk](</tmp/opencode/homedroid-2.0.2-arm64-v8a.apk>)**
   ```

   State size and any identifying detail (version, signing key, checksum
   prefix) in the same message.

## What does not work (verified)

- **Telegram bot upload** (`sendDocument`/`sendPhoto` via `api.telegram.org`):
  bots are capped at **50 MiB**; a 52.7 MB APK fails with `413 Request Entity
  Too Large`. Screenshots (hundreds of KB) are fine. Only use it when the user
  explicitly asks for Telegram.
- **Machine file tickets** (`POST /api/experimental/machine/file/ticket`):
  returns `403 "Machines are disabled; enable experimental.machines"`. Even
  with `"experimental": {"machines": true}` in `~/.config/opencode/opencode.jsonc`
  (applies live, no restart), a plain path is a `400 "Not a machine path"` —
  it needs a registered `<machine>:/…` worker, and `POST
  /api/experimental/machine` only creates an invite for a *remote* worker.
  Wrong tool for sharing a local file. Revert any flag you toggled.
- **Zopfli recompression** to squeeze a 52 MB APK under 50 MiB works in
  principle (Python `zopfli.zlib.compress`, strip the 2-byte zlib header and
  4-byte Adler trailer for raw deflate, re-align, re-sign), but blocksplitting
  on large `.so` files takes minutes. Ask before doing it; the user said
  "forget compress" once.

## Notes

- The file must be a real, complete artifact — never link a partial or
  unsigned build. For APKs, confirm the release signing (same certificate as
  previous builds) before sharing.
- Screenshots taken with `adb exec-out screencap -p` go to the same folder;
  send each as its own link or via Telegram `sendPhoto` when asked.
