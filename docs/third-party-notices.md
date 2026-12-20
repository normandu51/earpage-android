# Third-party notices

## Tencent Cloud SOE SDK

The Android app integrates the Tencent Cloud 智聆口语评测 (SOE, new product)
client SDK for cloud pronunciation assessment. With the learner's consent, the
take's audio and expected sentence are sent to Tencent Cloud for assessment.

| Component | Version/identifier | License / terms |
| --- | --- | --- |
| Tencent Cloud SOE Android SDK | `qcloud-soe-release-v2.0.10_8f3257c.aar` | Tencent Cloud service terms and the Tencent SOE SDK compliance guide |
| Gson | 2.8.5 | Apache License 2.0 |
| OkHttp | 4.2.2 | Apache License 2.0 |

The SDK runs in recording-evaluation mode and uses short-lived credentials
issued by `EarPageServer`; no permanent Tencent key is shipped in the app. The
audio-sending behavior, consent, retention, and vendor DPA checklist are
documented in `EarPageReact/docs/assessment-privacy.md` and
`EarPageServer/README.md`.

The cloud-only Android build no longer bundles Vosk, JNA, or the Vosk model.
