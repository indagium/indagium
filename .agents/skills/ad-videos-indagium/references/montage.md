# Cutting a video

`render.mjs` opens `engine.html` in its own headless Chrome and asks it to draw each frame from the data in `specs.js`. `music.mjs` writes the soundtrack from the same entry. Nothing is edited by hand, so a change is a changed number and a new render.

## Contents
1. A video
2. Card scenes
3. The camera
4. Other scene types
5. Helpers
6. Music and sounds
7. Sizes
8. Website clips and pictures
9. Pictures for the README and the user guide

## 1. A video

A complete small example, an 8 s vertical teaser made from the `F/tag` recording:

```js
'teaser':{w:1080,h:1920,dur:8,scenes:[
  {type:'hook',style:'light',dpw:1280,x:248,a:0,b:2,rec:'F/like',map:[[0,0],[2,40]],z:[3.4,3.6],
   lines:[['48,210',300,'fg',0,620],['log lines.',170,'b',.12,880]]},
  {type:'card',layout:0,style:'light',rec:'F/tag',dpw:1280,cur:1,a:2,b:5,h:880,dy:0,
   map:[[2,14],[2.6,46],[3.6,116],[4.1,146],[5,179]],
   cam:[[2,0,0,1.15],[2.65,0,36,2.7],[3.8,0,36,2.72],[4.3,0,0,1.25],[5,0,0,1.27]],
   heads:[H(2.05,4.95,[['Filter by']],[['package or tag.','b']])],
   box:[{t:3.2,e:3.75,x:7,y:108,w:326,h:26,c:'b'}],
   cnt:[{a:2.2,b:5,from:48210,to:12504,at:3.9,c:'b',small:'lines',after:'lines in this package'}]},
  {type:'cta',style:'light',a:5,b:8,tag:'Keep what matters.'}],
 music:{key:0,prog:'bright',parts:[['intro',0,2],['groove',2,5],['outro',5,8]],whoosh:[2,5],click:[2.6,3.51],keys:[],ding:[[3.9,76]]}},
```

Times are seconds from the start of the video. Scenes must follow each other without a gap: one's `b` is the next one's `a`. `style` is `'dark'` or `'light'` and should match the recording's theme.

## 2. Card scenes

A card is the recorded window in a frame, with a headline above and a counter below.

| Field | Meaning |
|---|---|
| `rec`, `dpw` | recording name and its width in dp |
| `map: [[second, frame], …]` | which recorded frame shows when. Two points close in time but far apart in frames speed it up; the same frame twice holds it |
| `cam: [[second, x, y, zoom], …]` | see below |
| `heads: [H(from, to, line, line)]` | headline; a line is a list of `[text, colour]` |
| `box: [{t, e, x, y, w, h, c}]` | outline from second `t` to `e`, in recording dp; take it from the `mark` boxes |
| `cnt` | counter: `{a, b, from, to, at, small, after, c}` counts, `{a, b, big, small, c}` shows words |
| `cur: 1` | draws the cursor and click rings. The recording itself has no cursor |
| `h`, `dy` | card height and vertical shift, in video pixels |
| `cont: 1`, `out: 0` | no entrance / no exit, when the same window continues in the next scene |
| `layout: 'top'` | wide video: large card under one headline line |
| `term` | the terminal box used in the MCP scene |

Colours: `fg` text, `b` blue, `g` green, `r` red, `a` amber, `v` violet. Keep red for the problem and green for the answer.

## 3. The camera

`x, y` is the top left corner of the visible area in recording dp, and `zoom` is video pixels per dp. In a Short the card is 1000 px wide, so it shows `1000 / zoom` dp across and `h / zoom` dp down.

Stay inside the recording, or its edge shows: `x ≤ 1280 − 1000/zoom` and `y ≤ 800 − h/zoom`. A zoom under `h / 800` always shows an edge.

- 1.15 shows most of the window; 1.5 to 1.7 makes log rows readable on a phone; 2.7 is for a panel.
- Let the camera arrive before the action, and hold still while people read.
- To follow a click, take the box from the log and centre on it.

## 4. Other scene types

- `hook` – big words over a dimmed recording. `lines: [[text, size, colour, delay, y]]`, `sub: [text, y, delay]`; `slam: 'r'` gives the hard red hit for the problem.
- `word` – words only, on the beat. With `list: 1`, one line per second.
- `cta` – icon, name, `tag` line, platforms, address. 4 s in a Short.

## 5. Helpers

`crash()`, `fold()` and `themes()` return whole story parts; `seg()` makes one-second steps from a list, each with an optional `[x, y, zoom]`; `sh(LIST, from, to, start)` reuses a Short's scenes at another time in a wide video. Prefer them to copies.

## 6. Music and sounds

120 BPM, so a beat is 0.5 s and a bar is 2 s. It is computed, so it is original and has no licence to clear.

- `prog`: `dark`, `bright` or `drive`. `key`: semitones up or down, so that the videos of a set differ.
- `parts: [[kind, from, to], …]` cover the whole video on whole seconds: `intro` (hook), `hit` (the problem), `groove`, `full`, `break` (tension, no beat), `drop` (the answer), `soft` (under a long explanation), `outro`.
- `whoosh` – scene changes. `click` – mouse clicks; `node clicks.mjs <video>` lists the times. `keys` – typing. `ding: [[second, note]]` – the moment something is found.

## 7. Sizes

- Shorts, Reels, TikTok: 1080×1920. Keep words out of the top 200 px and the bottom 300 px, where the apps draw their buttons.
- YouTube: 1920×1080.
- `make.sh` writes H.264, 60 fps, AAC, about −14 LUFS, which is what YouTube normalises to.

## 8. Website clips and pictures

The website keeps its green and cream look, so its material uses the themes Sage Paper and Gruvbox (dark) in place of Tokyo Night and Light. Only the app is shown: no headline, logo, music or end card.

- Record in a work folder of its own, because the names match the ad recordings: `node genweb.mjs`, then `JOBS=jobs-web.txt ./recall.sh`.
- Clips are the `web-*` entries in `specs.js` (`wv()`): scenes with `map` (seconds to recording frames), `cam` and `box`. `cont: 1` continues without a cross-fade. The first scene fades over the last, so the loop has no jump. End on the result.
- Longer walkthroughs that people start themselves (`web-device`, `web-tests-record`, `web-tests-run`, `web-diagram-walk`, 17 to 22 s) end in `{once:1}`, which leaves out the loop's opening blend. Take their poster from the most telling moment, not always the last frame.
- `./web.sh web-hero` writes a silent 30 fps `out/web-hero.mp4` and its last frame as `.webp` for the poster (needs `cwebp`). Aim for 9 to 14 s and about 1 MB.
- Pictures are in `shots.js`: `base` is the window, each `lens` an enlarged part `[recording, frame, dp width, x, y, w, h, zoom, left, top]`. Cut lenses on row edges, so no line is half shown. `./shots.sh crash` writes `shots/crash.png`, 1600×1000.
- The homepage's theme switcher uses plain stills: `M/looks` has one frame per built-in theme, scaled to 1920×1080 as `theme-<name>.webp`; `M/my` has the pictures of the other settings (`look-*.webp`, cropped to 1950×1219 px).
- `share.html` is the 1200×630 link preview.

## 9. Pictures for the README and the user guide

GitHub plays no video files from the repository, so `docs/images/` holds animated WebP. `docs/images/README.md` lists every file, its section and its source.

- Use a work folder of its own: `node genweb.mjs && node gendoc.mjs`, then `JOBS=jobs-doc.txt ./recall.sh`. One theme, Sage Paper.
- Clips are the `doc-*` entries in `specs.js`; `pick('web-hero',{},1)` takes single scenes of a website clip. `./doc.sh <outdir> doc-find` writes `find.webp`; `./doc.sh <outdir> <file.mp4>=<name>` converts a finished website clip instead of recording it again.
- `anim.mjs` packs the frames and needs `cwebp` and `webpmux`. Don't use `img2webp`: it keeps pixels that changed only a little, so pale traces of the old picture stay after every fade. Quality 34 keeps log text sharp. For a finished video, tolerance 6 ignores the noise between its frames, which halves the size (`Q=` and `T=` change both). Keep each file under 5 MB.
- A camera move over log text costs more than anything else, because every frame changes completely. Keep moves at 0.3 to 0.4 s, or cut. Render with `T=6`: together this took five clips from 8.1 to 5.3 MB.
- Slow effects need real time as well as frames: the diagram editor redraws 0.4 s after the last letter, so pause at the end of each line (`r.step(9, 70)`), or the picture never follows.
- `./doc-stills.sh <outdir>` makes the labelled window and the thread map.
- The code popup and a few dialogs show the full path of the work folder. Move the camera so that it stays out of view.
