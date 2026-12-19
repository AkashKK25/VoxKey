# VoxKey 2.0.0: what changed

## What you asked for
- **Downloads**: WorkManager. Background with a notification and Cancel, resumes after a lost
  connection or restart, checks free space first, verifies sizes, never leaves a half-installed model,
  retries on network errors, optional "Wi-Fi only".
- **9 local models**: the 3 originals (unchanged) + Parakeet Unified 0.6B, Moonshine Tiny/Base,
  Whisper Tiny/Base/Small (English). "Import from file" is kept and now validated.
- **Voice keyboard**: `'` and `"` flank the space bar; the old keyboard-switch button is now the
  letter keyboard; new `123` button opens numbers/symbols. Same height, volume bar, status text and light.
- **Letter / number / symbol keyboard**: same 228 dp height, shift (tap = once, double-tap = lock),
  auto-capital, backspace hold-repeat, Enter.
- **Haptics** on every key (switch in Setup, on by default).
- **Dark violet theme**, red listening mic, new icon (K3), app name **VoxKey** (package name unchanged, so models stay).
- **Setup screen** redesigned: mic, models, turn on keyboard.
- Extras you chose: status light shows real state; Enter honours Send/Search/Go/Next;
  model unloads after 3 min hidden or when Android is low on memory.

## Bugs fixed (from the audit)
Mic recorder races and busy-loop; non-atomic model extraction; duplicate downloads after returning to
Setup; rotation restarting a download; emoji split by Backspace; text typed into the wrong field if you
switched fields while it transcribed; leading space after `(`; no capital after a new line;
Enter ignoring the app's action; stale model after switching; model "installed" check that accepted
broken files; crash log that missed native crashes and kills.

## Small things I decided (tell me if you want any changed)
- Status text is now exactly "Loading Model..." / "Model Ready"; the level bar is hidden (not just invisible) when idle.
- Cancel keeps the partial download so you can Resume; Remove deletes it.
- The first model you download is selected automatically if the chosen one isn't installed.
- The keyboard remembers voice vs letters until the app process restarts.
- A model is refused with a message if the phone has less than 2x its estimated RAM.
- Setup shows storage used/free, a keyboard on/switch status, and a crash/kill report with device info.
- Mic start gives a firmer buzz. Version 2 / 2.0.0.
- No Undo button (the old README mentioned one that never existed). No long-press IME picker (your nav bar has it).

## Worth knowing
- **Parakeet Unified** often omits the final period; v2 punctuates more reliably.
- **Whisper Small** is slow to load and heavy (~1 GB RAM). Whisper/Moonshine take ~30 s per pass; longer
  recordings are split at pauses.
- Parakeet v2 dropped about half the words on one 47 s synthetic clip (existing behaviour, not changed).
  Proposal: apply the same pause-splitting to Parakeet.
- The CI debug key probably changes every build, so updates may not install over the old APK
  (uninstall first). Not touched. A fixed key would solve it if you want it.

## Not verified here
I could not build or run on a phone. Logic (download, install, text rules, segmenter) has 84 passing tests,
and the Kotlin compiles against the real Android SDK, but the layouts, Gradle build and real-device
behaviour (including Android 15 edge-to-edge) are untested. If the GitHub build fails, send me the log.
