# Tencent SOE Android integration

The Android app assesses takes with Tencent Cloud SOE (new product 1774) through
the bundled Android SDK.

## Configuration

1. For this implementation, run the local token server (`npm run start:local`
   in `EarPageServer`) and put its URL in `EarPageAndroid/gradle.properties`;
   the current debug configuration points at
   `http://192.168.1.108:8787/soe-token`. Production SCF/API Gateway deployment
   is deferred; when it is available, use its HTTPS endpoint instead:

   ```properties
   earpage.assessmentTokenUrl=https://your-api-gateway.example/soe-token
   ```

   The default is empty; with no endpoint the app reports
   `cloud_not_configured` and does not offer an unratable record action. This is
   configuration, not a Tencent secret.
2. Download the matching Android SOE AAR from the Tencent Cloud console when
   updating the SDK. The current bundled file is
   `app/libs/qcloud-soe-release-v2.0.10_8f3257c.aar`; keep the README/notices in
   sync when upgrading.

## Runtime

- `AssessmentCapability` decodes the take to 16 kHz mono PCM, fetches a
  short-lived credential from the token service, and runs the SDK's recording
  mode (`recordAudioData` with `REC_MODE=1`).
- The expected text is used as `ref_text`; sentences over 30 words use paragraph
  mode, and the provider scores are mapped to the bridge result.
- The page must pass `consent: true`; the native layer rejects the call before
  decoding or fetching credentials when consent is absent.
- The active assessment path has no platform speech recognizer and no speech
  recognition query. The only platform permissions are network and microphone.
- Debug builds on Android 17+ (target SDK 37) request `ACCESS_LOCAL_NETWORK`
  before loading so LAN media/token servers work; the release manifest does not
  include the local-network permission because production endpoints are remote.
- The SDK AAR has no native `.so` files. After removing Vosk/JNA, the only
  packaged native library is `libandroidx.graphics.path.so` (Compose); all
  ABIs have LOAD alignment `0x4000` (16 KB). Re-run the check if a future SDK
  update adds native code.
- Temporary credentials are cached in memory until shortly before expiry. Never
  log credentials or the token endpoint response.

- Cloud-only build sizes after Vosk removal (measured 2026-12-19): debug 30 MB
  arm64 / 30 MB universal; release 1.7 MB arm64 / 1.7 MB universal (unsigned).
  The APKs contain no Vosk model, `libvosk`, or JNA libraries.

## Verification

```bash
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
  ANDROID_USER_HOME="$PWD/.android-home" GRADLE_USER_HOME="$PWD/.gradle-home" \
  ./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

Device checks require a configured token service and the user's Tencent account;
see the change tasks.
