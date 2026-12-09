# Third-party notices

## Vosk offline speech recognition

The Android app bundles Vosk for on-device sentence assessment when the
platform on-device recognizer is unavailable.

| Component | Version/identifier | License |
| --- | --- | --- |
| `com.alphacephei:vosk-android` | 0.3.75 | Apache License 2.0 |
| `vosk-model-small-en-us-0.15` | 0.15 | Apache License 2.0 |

The app ships the Apache 2.0 license text and attribution at
`app/src/main/assets/licenses/vosk.txt`. Vosk runs locally and does not
collect audio or telemetry; no learner audio is uploaded for assessment.

The iOS app does not bundle Vosk and keeps its platform `SFSpeechRecognizer`
path.
