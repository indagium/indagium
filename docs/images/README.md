# Pictures in the README and the user guide

The animated pictures here are drawn by the repository's skill
[`ad-videos-indagium`](../../.agents/skills/ad-videos-indagium/SKILL.md), like the clips on
[indagium.com](https://indagium.com/). It runs the real app off screen, so no private data can appear in them.
The logs, the shop app TideCart and the phone are invented; the AI's answers and the dictated sentence are scripted.

GitHub shows animated WebP and GIF in Markdown, but it does not play a video file from the repository. WebP is much
smaller than GIF, so everything here is WebP.

## Rules

- At most 5 MB per file and 35 MB in total.
- 1280 pixels wide, 12 frames per second, no sound, 5 to 20 seconds, endless loop.
- Light theme **Sage Paper**. Clips taken over from the website keep their theme.
- Zoom in until the log text is easy to read at the width of a GitHub page.
- Only invented data. Never use a real log.
- Lower case names that say what is shown. Write alt text that tells the story of the clip.
- Say in the text when an answer, a result or the phone is staged.

## Making them again

Set up the skill's work folder, then:

```bash
node genlog.mjs && node gendata.mjs && node genweb.mjs && node gendoc.mjs   # the invented logs
JOBS=jobs-doc.txt ./recall.sh                                               # the recordings
./doc.sh <this folder> doc-find doc-compare                                 # one or more clips
./doc.sh <this folder> <repository>/site/assets/media/web/home-sync.mp4=video-sync   # from a finished website clip
```

`doc-find` in `specs.js` becomes `find.webp`, and so on.

| File | Used in | Made from |
|---|---|---|
| `start.webp` | Guide §2 | `doc-start` |
| `window.webp` | Guide §3 | still, `overview.html` |
| `layout.webp` | Guide §3 | `doc-layout` |
| `zip.webp` | Guide §4 | `doc-zip` |
| `filter.webp` | README, guide §6 | `doc-filter` |
| `highlight.webp` | Guide §7 | `doc-highlight` |
| `sequences.webp` | Guide §8 | `doc-sequences` |
| `find.webp` | Guide §10 | `doc-find` |
| `thread-map.webp` | Guide §11 | still from the recording `U/threads` |
| `crash.webp` | Guide §12 | `doc-crash` |
| `compare.webp` | Guide §14 | `doc-compare` |
| `shared.webp`, `notes.webp`, `cases.webp` | Guide §15 | `doc-shared`, `doc-notes`, `doc-cases` |
| `diagram-draw.webp`, `merge.webp`, `format-csv.webp`, `slow.webp`, `test-issue.webp` | Guide §28 | `doc-diagram-draw`, `doc-merge`, `doc-format-csv`, `doc-slow`, `doc-test-issue` |
| `diagram.webp` | README, guide §15 | `sequence-diagram-workspace.mp4` |
| `code.webp` | Guide §16 | `doc-code` |
| `video-sync.webp` | README, guide §20 | `home-sync.mp4` |
| `dictate.webp` | Guide §21 | `doc-dictate` |
| `ai.webp` | README, guide §22 | `doc-ai` |
| `capture.webp` | README, guide §29 | `demo-device-capture.mp4` |
| `ai-tests-recording.webp`, `ai-tests-running.webp` | Guide §30 | the videos of the same name |

The guide also shows a few stills from `site/assets/media/posters/`.
