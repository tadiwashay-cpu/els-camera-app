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
- `com.elscamera.camera`: the camera. `CameraController` (Camera2, one thread of its own),
  `VideoRecorder` (encoder, `SoundRecorder`, writer thread), `Mp4Writer` (our own, so a video
  survives the app being closed: `VideoRecorder.recoverAll()` at the next start), `PhotoSaver`
  (JPEG, DNG), `MediaFiles` (gallery). `Plan` decides per recording: ELS live, after or off,
  and what the camera delivers. `ElsPath` puts `ElsRenderer` between camera and encoder; if it
  can't start, the video is filmed plain and queued for `ElsFinishService`.
  Plain Java with tests: `Plan`, `Sizes`, `Turn`, `Zoom`, `ShutterSteps`, `ScreenLayout`, `FrameClock`,
  `SoundClock`, `FileNames`, `Mp4Index`, `Avc`.
- `com.elscamera.app`: the screen (`MainActivity`, `CameraLayout`, `PreviewOverlay`),
  `SettingsActivity`, finishing after filming (`ElsFinishService`, `ElsFinisher`), motion
  photos, the log (`ElsDiagnostics`), the phone check's dialog.
- Looks only the finishing can make (Signature colour, blend, 60 fps, 0.995x) make Auto finish
  after filming: `ElsPhoneCheck.looksOn()`. Motion photos and RAW exclude each other.
- Modes (build 6): LAPSE (`VideoRecorder.setLapse`: single captures, frames stamped 1/30 s
  apart, finished with the calm path), SLOW (half speed: the finishing makes the frames between),
  VIDEO, PHOTO. `Plan.extra` carries slow, lapse and gimbal to the finishing. By hand:
  `Manual`, `ManualPanel`. `PreviewWatcher` copies the preview (PixelCopy) for `PictureTools`
  (histogram, zebras, peaking). `WindFilter`. Flat colours: `ElsRenderer.PREF_FLAT`.
- Build 7: night photos (`NightLight` exposes and copies, `NightMerge` lines up and mixes 6-8
  pictures of up to 8 MP, saved by `PhotoSaver.night`); 9:16 cut when finishing (`FaceTrack`, faces
  from the camera's own detector, kept in files/els_faces); `VoiceFilter`; level bar while
  filming; hyperlapse from 2x. Night, RAW and motion photos exclude each other.
- 60 fps and motion blend (`ElsMotionBlend`): the owner saw torn edges. Now the halfway frame
  has its own movement (`HALF_FLOW`: of the movements nearby, the one that makes both frames
  agree), and what can't be trusted fades softly (`TRUST`, `SOFTEN`), never with a hard edge.
  Checked by hiding every second frame of the owner's videos: badly wrong pixels 1.9% -> 0.6%.
- Build 8: smooth zoom (`ZoomRide`: ease curve, `EaseGraph` to draw it; tap = ride, hold = three
  times slower, pinch = follows softly). `ElsMotionEstimator` takes the zoom out before it
  measures the turn: before, zooming while filming lost the tracking. "Copy for TikTok": a second
  9:16 file, at most 1080x1920, queued in `ElsFinishService` once the video itself is done.
- Zilem (zilemmethod.com, the owner asked, Dec 2026): copies the streams, changes only the MP4
  container. Its own FAQ says players may then show 0:00 or play only the sound, so the
  container is probably made wrong on purpose so that TikTok leaves the video alone. Not
  proven: no file of theirs looked at yet. Our copy is a normal, correct MP4.
- Build 9, steadier. Finishing: `ElsOfflinePath` solves for the calmest path inside the margin
  (smoothing spline + limit per frame, ADMM; `ElsWarp.limit`), start and end included; lost frames
  are filled in (`fillGaps`: the finisher passes null for them); the crop suits the video
  (`chooseCrop`, 1.08-1.35); the horizon is levelled (`LevelTrack`, gravity kept in the faces file).
  Live: `ElsPathSmoother.glide` plans over the lookahead and past it along a straight line. More
  `GLIDE` looks steadier in numbers but swings past the end of a pan, and without `BEYOND`
  footsteps come out bigger: keep `testNoSwaying`.
  `ElsShutterMeter` measures the readout time from the tracks (Redmi 12C: about 0.5-0.6 of a frame).
- Tracking: corners are looked for at half size, weak ones only while there are few points: 10 times
  faster (the whole measuring takes 44% less time on a computer), and dark videos lose tracking half as often. GPU tracking live was looked at and turned
  down: on the Redmi the GPU takes 7.5 ms a frame, the processor 2-6; the time went into
  finding points (22-74 ms in the old logs). The finisher now uses whichever is faster.
- OIS: asked for wherever the lens has it (it also takes away blur); ELS measures the picture that
  comes out, so it corrects what is left. The phone's own electronic stabilization stays off.
- Measured on the owner's 7 clips by block matching (not our tracker), before -> after, summed:
  finishing typical jolt -19%, worst 5% -30%; live Standard typical -19%, worst -4%; live Extra
  steady -5% / -11%. The bench was in a scratch folder: write it again if needed.
- `design/mockups`: the approved screens (build 3). `design/logo`: the logo.
- Java 17, no libraries so far. Tests: `./gradlew testDebugUnitTest`.
- Without an Android SDK: compile with `javac` against Robolectric's android-all jar (Maven
  Central; it limits downloads, so fetch it once). `aapt2` (apt) checks the resources. The screen,
  camera and recorder can be run with Robolectric (stand-ins for its androidx.test classes, a fake
  gallery, `ShadowCameraManager`): build 1 was checked that way, screenshots included.

## Version 1 (agreed Dec 2026)
Video with full ELS, photos, **RAW (DNG)**, motion photos, zoom, flash, tap to focus and
exposure, the sharpness slider, front and back cameras. Later: manual controls, slow motion,
time-lapse and the rest.

Four big builds (the owner's choice: few builds, each with a lot in it). Do everything that can
be tested without a phone before asking for a build; collect the logs from all phones, then fix
everything in one go. Aim for 8 to 12 builds in total. Pushes don't build; start one with
`gh api -X POST repos/tadiwashay-cpu/els-camera-app/actions/workflows/build.yml/dispatches -f ref=main`.

**Build 1: camera**
- Camera2 preview at the right shape and way up on every screen ratio; permissions; front and
  back; surviving pause, calls and other apps taking the camera.
- Photos: JPEG to MediaStore, orientation, flash, tap to focus and exposure, zoom. RAW:
  DngCreator, only where the camera lists the RAW capability, JPEG saved next to it.
- Plain video with sound: MediaCodec or MediaRecorder, sizes including 4:3 (1920x1440),
  bitrate from `ElsBitrate`. Never lose a recording: keep what was filmed if anything fails.
- A simple, clean screen laid out like design/mockups, so build 3 only has to finish it.
- Everything the camera does and every failure goes to `ElsDiagnostics`: one log per phone has
  to be enough to find a bug.

**Build 2: ELS**
- Live through `ElsRenderer` (modes, governor, frame rate guard, frame memory).
- After filming: arm `ElsFinishService`, `ElsPhoneCheck.after()` for Auto / Live / After, the
  phone check at the first start, "Finishing n% - keep ELS open".
- The sharpness slider (0-10, default 3, `ElsSharpen`; below 10 ask the camera for
  EDGE_MODE_OFF).

**Build 3: the full app**
- Motion photos (`ElsMotionRecorder`; stay IS_PENDING until the video is in), 60 fps, 0.995x,
  motion blend, Signature colour, the approved interface in full, settings, accent colour.

**Build 4: release candidate**
- Fixes and speed; a release key in GitHub secrets, privacy policy, opt-in crash reports,
  store texts, free/Pro split, trademark check of the name, legal advice on the move.
- Done: `release.yml` (needs the secrets ELS_KEY and ELS_KEY_PASSWORD), `store/` (privacy policy,
  store texts, first look at the name), a question after a crash. Open, the owner's: the key, the
  split, a contact address, "ELS" (Brother has a US trademark in class 9), a lawyer.
- No "Super Steady" in texts: it is someone's trademark. The mode is "Extra steady".

## Known about the phones
Redmi 12C (MediaTek, 2.9 GB, Android 14), the weakest target:
- No gyroscope: motion is measured from the picture. Analysis takes 30-45 ms a frame.
- 1920x1440 at 30 fps plain and 1080p with live ELS are fine. 2560x1440 gives about 26 fps.
- Frame rate ranges: no fixed 24 fps; has 20-20. Photos up to 4080x3072, no 50 MP mode. The
  full size is only in getHighResolutionOutputSizes(); the normal list ends at 3264x2448.
- Build 1's log (Dec 2026): 1920x1440 plain at a steady 29.6 fps, none dropped, 59 Mbps; RAW
  saved in 0.4 s; filming began about 1.4 s after the press. Speed test: analysis 26.6 ms,
  graphics 19.7 ms, so "weak": live up to 1080p, above that after filming.
- AVC encoder up to 2560x1440, 168 Mbps stated; 70 Mbps is what works. HEVC not for 1440.
- Android closes the app when frames take much over 72 MB, and closes it while finishing:
  finishing saves its progress and carries on.
- No performance hints, no sustained performance mode.
- Camera frames can carry a 90 degree turn in the SurfaceTexture matrix: respect it.
- Bitmaps shown in views must be copies if their source can be recycled.
- Build 2's log (Dec 2026): live 1920x1440 a steady 29.6 fps; live 2560x1440 far too slow (13-25
  fps). 2560x1440 filmed plain and finished: 15 s of video took 79 s. Android closed ELS twice
  in the background for lack of memory.
- Dark videos (Dec 2026): both ways, live and after filming, in a very dark room, and about as dark
  as the phone's own camera. It is the light, not ELS. So `LowLight`: 20 fps in the dark, and
  `ElsToneAdapter.setDarkOnly()` brightens dark scenes, live and when finishing (`PREF_NIGHT`, on by
  default; plain video with ELS off is only filmed at 20 fps).
- Build 5's log (0.9.5): the owner's dark room is 30 ms at ISO 7400, the camera's most. 20 fps
  never started; probably shorter exposures in the preview, so the limit was lowered, and the
  log now has "light in the preview". 2560x1440 finished with 60 fps and blend: 7 times the
  video's length; 60 fps alone or the plain finish: 4 to 6 times. Nothing failed.
- Ghosts in the dark (the owner saw them): the noise cleaning took faint movement for noise.
  Now told by small patches and how dark it is (`ElsTemporalNr.patchWeight`), and half the
  added motion blur.
- Videos shared through a chat come in at 720p: judge quality from the original files.
The owner now only has the Redmi 12C and a tablet to test on. Wanted later: OPPO, Tecno, Huawei
(no Google Play: AppGallery), Samsung.

## Not proven on a phone yet (Dec 2026)
Build 1 ran on the Redmi 12C without errors. Its log doesn't show: flash, touch to focus, the
front camera, long videos, a video cut off and recovered, leaving the app while filming.
Seen working in logs: motion photos (0.1.4), 60 fps, motion blend, Signature colour, 0.995x, dark
brightening when finishing. Not yet: sharpening, motion photos in Xiaomi's gallery, "Only while
charging", 20 fps in the dark, the tablet, and all of build 6: settings by hand, slow motion,
time-lapse, gimbal, all of builds 7, 8 and 9, histogram, zebras, peaking (PixelCopy may give a turned picture on some
phones), flat colours, wind, less ghosting.

## Ideas for later
From the talk about other apps, not done: HEVC where it suits, 50 MP photos where offered, a
180-degree shutter lock. True 120 fps slow motion where the camera has
it (see "high speed" in the log).
