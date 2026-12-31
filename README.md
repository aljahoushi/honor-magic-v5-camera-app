# Unseen

A camera for the Honor Magic V5 that shows what the eye and the stock camera don't. Everything runs on the phone; the app has no internet permission.

- Build: `gradle testReleaseUnitTest assembleRelease` (needs the Android SDK; set `sdk.dir` in `local.properties`)
- Signing is not in this repository. Put `unseen.jks` and a `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) in the project root. Without them the release APK is built unsigned. An update signed with another key can't install over an existing one.
- Each mode is a shader in `app/src/main/assets/shaders`, wired together in `Renderer.kt`.
