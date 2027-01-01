# Unseen

A RAW burst camera for the Honor Magic V5. Everything runs on the phone; the app has no internet permission.

**Photo** shoots 8 to 12 RAW frames per press, aligns them to about a tenth of a pixel, merges the real sensor samples onto a finer grid, then applies its own colour, tone and HDR. **Lab** holds nine live ways of seeing: pulse, tremor, motion, vanish, time slice, echo, hidden colour, dark stacking and dog vision.

How a photo is made:

1. `CameraRig.kt` picks the route to each lens. Honor only runs the optical stabiliser through its combined camera, so that comes first, asking for the lens's own RAW. If the phone refuses, it falls back to the combined RAW, the lens on its own, then Honor's JPEG.
2. `Darkroom.kt` runs the `raw_*.frag` shaders: guide, align, trust (rejects anything that moved), shape, gather, resolve, finish.
3. `Saver.kt` writes a Display P3 JPEG with an HDR layer on Android 14 or later, and optionally the merge as a 16-bit linear DNG.

What a Magic V5 (MBH-N49, Android 17) reports: cameras 0 (main), 3 (ultrawide) and 4 (3.1x) each give RAW, and camera 2 combines them from 1x up. The ultrawide is therefore opened on its own. Every lens claims to have no stabiliser, so the app requests it on camera 2 regardless.

- Build: `gradle testReleaseUnitTest assembleRelease` (needs the Android SDK; set `sdk.dir` in `local.properties`)
- Signing is not in this repository. Put `unseen.jks` and a `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) in the project root. Without them the release APK is built unsigned. An update signed with another key can't install over an existing one.
- Lab modes are shaders in `app/src/main/assets/shaders`, wired together in `Renderer.kt`.
