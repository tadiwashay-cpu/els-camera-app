# ELS Camera (closed source)

## The rule that matters most
This app replaces a GPL app, a fork of Open Camera (repository `els-camera-`). It must contain
none of Open Camera's code.
- Never open, search, copy from or attach `els-camera-`, Open Camera, or any other GPL camera
  app while working here. Write camera code from Android's documentation (developer.android.com)
  and Google's Apache-licensed samples. Don't rewrite Open Camera code from memory either.
- No GPL, LGPL or AGPL libraries. Before adding any library, check its licence and list it in
  THIRD_PARTY.md.
- What was moved here in the first commit are files written for ELS. They were compared with
  Open Camera's source as it was before ELS: no run of three matching lines (blank lines,
  comments, imports and lines under 12 characters left out). Files tied to Open Camera's
  classes (the camera screen, settings helpers) were left behind on purpose.

## Working with the owner
- Works from a phone and a tablet, has no PC: builds run on GitHub Actions; send the link to
  the APK artifact. Test builds are signed with debug.keystore; never use it for a release.
- Wants plain, short, honest answers, limits included. Say what wasn't tried on a phone.
- No model names in the code, commits or texts. No personal details in the app or in requests.
- Diagnostics stay on the phone unless the user exports them.
- iPhone-like feel is fine; no Apple branding, icons or copied layouts.

## Layout
- `com.elscamera.engine`: stabilization, tracking, colour, noise, motion blend, phone check.
  `ElsRenderer` sits between the camera and the video encoder: give it the encoder's surface,
  point the camera at `getInputSurface()`.
- `com.elscamera.app`: finishing after filming (`ElsFinishService`, `ElsFinisher`), motion
  photos, the log (`ElsDiagnostics`), the phone check's dialog. `MainActivity` is a stand-in.
- `design/mockups`: the approved screens (step 8). `design/logo`: the logo.
- Java 17, no libraries so far. Tests: `./gradlew testDebugUnitTest`.

## Version 1 (agreed Dec 2026)
Video with full ELS, photos, **RAW (DNG)**, motion photos, zoom, flash, tap to focus and
exposure, the sharpness slider, front and back cameras. Later: manual controls, slow motion,
time-lapse and the rest.

Build order, one test build each, tried on a phone before the next:
1. Camera2 preview at the right shape and way up on every screen ratio; permissions;
   switching between front and back; surviving pause, calls and other apps taking the camera.
2. Photos: JPEG to MediaStore, orientation, flash, tap to focus and exposure, zoom. Then RAW:
   DngCreator, only where the camera lists the RAW capability, JPEG saved next to it.
3. Video: MediaCodec or MediaRecorder with sound, sizes including 4:3 (1920x1440), bitrate
   from `ElsBitrate`. Never lose a recording: keep what was filmed if anything fails.
4. ELS live through `ElsRenderer` (modes, governor, frame rate guard, frame memory).
5. After filming: arm `ElsFinishService`, `ElsPhoneCheck.after()` for Auto / Live / After, the
   phone check at the first start, "Finishing n% - keep ELS open".
6. The sharpness slider (0-10, default 3, `ElsSharpen`; below 10 ask the camera for
   EDGE_MODE_OFF), motion photos (`ElsMotionRecorder`; stay IS_PENDING until the video is in).
7. The approved interface in full, settings, accent colour.
8. Before release: a release key in GitHub secrets, privacy policy, opt-in crash reports,
   store texts, free/Pro split, trademark check of the name, legal advice on the move.

## Known about the phones
Redmi 12C (MediaTek, 2.9 GB, Android 14), the weakest target:
- No gyroscope: motion is measured from the picture. Analysis takes 30-45 ms a frame.
- 1920x1440 at 30 fps plain and 1080p with live ELS are fine. 2560x1440 gives about 26 fps.
- Frame rate ranges: no fixed 24 fps; has 20-20. Photos up to 4080x3072, no 50 MP mode.
- AVC encoder up to 2560x1440, 168 Mbps stated; 70 Mbps is what works. HEVC not for 1440.
- Android closes the app when frames take much over 72 MB, and closes it while finishing:
  finishing saves its progress and carries on.
- No performance hints, no sustained performance mode.
- Camera frames can carry a 90 degree turn in the SurfaceTexture matrix: respect it.
- Bitmaps shown in views must be copies if their source can be recycled.
Other testers: Redmi Pad, OPPO, Tecno, Huawei (no Google Play: AppGallery), Samsung.

## Not proven on a phone yet (Dec 2026)
Carrying on after being closed, 60 fps, 0.995x, motion blend, Signature colour, motion photos
in Xiaomi's gallery, the phone check and its limits (24 ms analysis, 14 ms graphics).

## Ideas for later
GPU tracking while filming; a "gimbal" path (still, even pans, level horizon, bigger crop,
footstep bob); face-aware framing; wind reduction; vertical video; hyperlapse; night video at
20 fps; zebras, focus peaking, histogram, flat profile.
