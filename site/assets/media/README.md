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
  plays them while they are on screen, adds the pause button under each, and
  leaves them still with Reduce Motion.
- Pictures are 1600x1000 with the important rows enlarged. The `-full` version
  is the plain window at 2880x1800, used by `data-full`.
- `posters/theme-*.webp` (1920x1080) are the same window in each of the 20
  built-in themes, for the theme switcher on the homepage. The log sits at the
  same place in all of them, so nothing jumps. A new built-in theme needs its
  picture and its button in `index.html`, and the number in the text.
- `posters/look-panels`, `look-tabs` and `look-text` show other settings: tabs
  on the left, pill tabs with round corners, a larger log font.
- `posters/share.png` is the 1200x630 link preview.

## Capture, AI tests and Sequence diagrams walkthroughs

Also made with the `ad-videos-indagium` skill. They play on click and have no
sound:

- `web/demo-device-capture.mp4` (18.2 s) on the Capture page
- `web/ai-tests-recording.mp4` (22 s) and `web/ai-tests-running.mp4` (21 s) on
  the AI tests page
- `web/sequence-diagram-workspace.mp4` (17 s) on the Sequence diagrams page

All are H.264, 30 fps, 1280x800. The real app talks to a stand-in `adb` that
plays a drawn phone with the invented TideCart shop app: the log rows, taps,
recording, test run and saved archive go through the app's own code. The AI
agent and the judge are a local demo model with scripted answers. The folder in
the save box is shortened to its last part.

Pictures: `ai-tests-results`, `ai-tests-authoring` and
`demo-device-capture-launcher`, 1600x1000 with the important part enlarged; the
`-full` versions show the plain recording.
