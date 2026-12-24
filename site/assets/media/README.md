# Website video media

Put original screen recordings in this folder as `.mov` files. They remain
local source material and are intentionally not published with the website.

The `web/` folder contains the optimized `.mp4` versions used by the site. The
deployment workflow includes those web-ready assets and excludes `.mov` files.

The `posters/` folder contains the stills: posters for the web videos, page
pictures, and their `-full` versions for click to enlarge.

## Homepage clips and page pictures

The eight `web/home-*.mp4` clips, their posters and the page pictures
(`posters/crash.webp`, `filter`, `fold`, `notes`, `diagram`, `diagram-review`,
`ai`, `sync`, `anr`, `dlt`, `dlt-tags`, `dlt-split`, `json`, `bugreport`) are
made with the `ad-videos-indagium` skill, section 8 of its `montage.md`. They
show the real app in the themes Sage Paper and Gruvbox, which suit the page.
The logs and the TideCart shop app are invented, the AI answer is scripted, and
the phone is a drawn demo app.

- Clips are H.264, silent, 30 fps, 1280x800 (`home-crash` is 1600x1000). They
  loop without a jump, and each poster is the clip's last frame. `clips.js`
  plays them while they are on screen and leaves them still with Reduce Motion.
- Pictures are 1600x1000 with the important rows enlarged. The `-full` version
  is the plain window at 2880x1800, used by `data-full`.
- `posters/share.png` is the 1200x630 link preview.

## Device capture walkthrough

`demo-device-capture.webp` is a representative frame at 11 seconds from the
capture clip on the Capture page, and `demo-device-capture-launcher.webp` shows
the New capture launcher at 0.5 seconds. Both use the same crop as the web clip.

The device-capture source frame includes a 3104x2024 desktop recording. Its web
video removes the surrounding black desktop margins with a 2880x1800 crop at
x=112, y=76, then scales to 1920x1200. The clip is H.264, silent, and 30 fps;
the launcher and video-poster WebPs are 1600x1000.

## AI tests page videos and screenshots

The AI tests walkthroughs use two Desktop originals, both 3840x2192; the full
desktop frames are used without cropping. The original `.mov` files are not
copied or published:

- `Screen Recording 2026-10-14 at 20.15.04.mov` — recording and reviewing steps
- `Screen Recording 2026-10-14 at 20.16.36.mov` — running a test case

The web videos scale the full frame to 1920x1096 and use H.264, silent, 30 fps,
faststart MP4 encoding:
`web/ai-tests-recording.mp4` (60.333008 seconds) and
`web/ai-tests-running.mp4` (101.633333 seconds). Their 1600x914 WebP posters
are `posters/ai-tests-recording.webp` (frame at 13 seconds) and
`posters/ai-tests-running.webp` (frame at 37 seconds).

The full-resolution screenshot `posters/ai-tests-authoring-full.webp` is a
3840x2192 frame at 42 seconds from the recording walkthrough; its 1920x1096
preview is `posters/ai-tests-authoring.webp`. The run results image
`posters/ai-tests-results-full.webp` is a 3840x2192 frame at 100 seconds from
the test run; its 1920x1096 preview is `posters/ai-tests-results.webp`.

## Sequence diagram workspace walkthrough

The sequence diagram feature page reuses the public guide animation
`docs/images/gif-11-sequence-diagram-workspace.gif` as its source. The 1280x726,
10 fps, 20-second GIF was converted to `web/sequence-diagram-workspace.mp4`
using H.264, silent audio, and faststart; the poster
`posters/sequence-diagram-workspace.webp` is a WebP still from 8 seconds. The
guide GIF remains the source used by repository Markdown; no new screen
recording was added.
