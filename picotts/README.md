# Pico TTS

A standard Android speech engine (TextToSpeechService) built from the SVOX Pico sources, with its
voices: English (US, UK), German, Spanish, French and Italian.

Pico is distributed as a separate, optional APK in MG4Link's GitHub Releases. Choose it in MG4Link
under *Settings → Sound → Voice for app commands* to speak a command to the phone's assistant (#71).
Other apps can also use it through Android's `TextToSpeech`.

- `src/main/cpp/pico/` and `src/main/assets/lang/`: SVOX Pico engine and voices, unchanged, from
  the AOSP `external/svox` sources as kept in [naggety/picotts](https://github.com/naggety/picotts)
  (commit 21089d22). Apache License 2.0, see `NOTICE`.
- `src/main/cpp/pico_jni.c` and the Kotlin code: the JNI binding and the Android engine.

Build the unsigned APK with `./gradlew :picotts:assembleRelease`. Sign it with the standalone
Pico release key. Raise `versionCode` for updates and update the release URL and SHA-256 in
MG4Link's `PicoVoice.kt` when publishing a new standalone build.
