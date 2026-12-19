# VoxKey (Android)

A voice keyboard that works completely on your phone. Your audio is never sent anywhere: speech
recognition runs on-device with [Sherpa-ONNX](https://github.com/k2-fsa/sherpa-onnx) and open
speech models from NVIDIA, OpenAI and Moonshine AI.

## Features
- **Tap or hold the mic to dictate.** Live level bar, automatic capital letters and spacing.
- **Quick punctuation** around the mic: `, . ! : ? -`, plus `'` and `"` beside the space bar.
- **Letter keyboard and numbers/symbols** when you need to type: the keyboard icon opens letters,
  `123` opens numbers and symbols. Same height as the voice keyboard.
- **Enter does what the app asks** (Send, Search, Go, Next) and a new line otherwise.
- **Nine local models**, all downloaded once from the Sherpa-ONNX release page, or imported from a file.
- **Reliable downloads**: runs in the background with a notification, resumes after a lost
  connection or a restart, checks free space first, can be cancelled and resumed, optional Wi-Fi only.
- Frees the model's memory when the keyboard has been hidden for a while or the phone is low on memory.

## Models
| Model | Download | Notes |
|---|---|---|
| Parakeet 110M | ~100 MB | Fast and light, English (default) |
| Parakeet 0.6B v2 | ~460 MB | Most accurate English |
| Parakeet 0.6B v3 | ~466 MB | 25 European languages |
| Parakeet Unified 0.6B | ~478 MB | Newer Parakeet, English. Often leaves off the final period |
| Moonshine Tiny | ~29 MB | Tiny and very fast, English |
| Moonshine Base | ~106 MB | Small and fast, English |
| Whisper Tiny | ~113 MB | English |
| Whisper Base | ~199 MB | English |
| Whisper Small | ~606 MB | English, best Whisper accuracy here, slow on most phones |

Whisper and Moonshine handle about 30 seconds at a time, so longer recordings are split at the
quietest moment near the limit.

## Build
The easiest way is GitHub Actions: upload this folder to a repository and run the
**build-apk** workflow (it downloads the Sherpa-ONNX AAR itself). The APK is attached to the run.

For Android Studio: put `sherpa-onnx-2.0.2.aar` in `app/libs/`
(from the [Sherpa-ONNX releases](https://github.com/k2-fsa/sherpa-onnx/releases)), then open the
folder (AGP 8.7.3, Kotlin 2.0.21, compileSdk 35, minSdk 26).

## Use
1. Open **VoxKey**, allow the microphone.
2. Download a model (or import a `.tar.bz2` you already have).
3. Tap **Turn on VoxKey**, then **Switch to VoxKey**.

The package name is still `com.parakeet.voicekeyboard`, so models and settings from earlier
versions carry over.
