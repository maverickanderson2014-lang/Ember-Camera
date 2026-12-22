# Ember

A black, minimal camera app for the Galaxy S25.

- **Looks:** Cinematic (matched to a sample video: soft contrast, blue-green shadows, warm skin, film grain), Natural (untouched, highest quality), Golden, Blue Hour, Mono. You see the look live, and it is baked into the photo or video when you save.
- **Faces:** turn on FACES and, after you shoot, Ember finds every face and covers it with a hand-drawn coral circle that wiggles like a choppy 2D animation and follows the face.
- **2D ME (video):** after you record, you (and only you) turn into a drawing while the background and other people stay real. Your face gets the orange circle (or gets drawn too).
  - 8 styles: Comic (Spider-Verse), Anime, Sketch, Manga, Neon, Paint, Pop Art, Pixel.
  - 8, 12 or 24 drawings a second, bold / thin / no outline.
  - Full-body finder (Google ML Kit subject segmentation) finds you head to feet and tells people apart; the older selfie finder is still there as FAST.
  - No clipping: between drawings, the spots you move into are filled with what was behind you a moment earlier, so the real you never shows outside the drawing. Blurry frames where the finder loses you are bridged using where your face went.
  - If more than one person is in the clip, Ember asks you to tap your face once.
- **Photo quality (MORE):** Samsung's own NIGHT, HDR, AUTO, PORTRAIT and RETOUCH processing (the NORMAL button on top flips through them), JPEG / Ultra HDR / RAW + JPEG (DNG), standard or maximum size, JPEG quality, detail (crisp or clean), self-timer. Edited photos keep their camera details (EXIF).
- **Video quality (MORE):** 4K 24/30/60 and HD 24/30/60, 10-bit HDR video, bitrate (standard / high / max), stabilization (on / steady / off).
- **Pro:** ISO, shutter speed, white balance, manual focus and exposure. Tap to focus, pinch to zoom, volume buttons take the shot.
- **Screen helpers (MORE):** grid, level, live histogram, focus peaking, zebras.

Photos and videos go to the DCIM/Ember album. When a look, the face circle or 2D ME is used, the untouched recording is also kept in DCIM/Ember/Originals (you can turn this off).

## Install

Download `Ember.apk` from the latest release on your phone and open it.

GitHub Actions builds the app on every push to `main`.
