---
name: ad-videos-indagium
description: Make Indagium promo and demo videos from start to finish - scenario, invented logs, recordings of the real app without the user's data, montage, original music, checks, covers and upload texts - as vertical Shorts/Reels/TikToks and 16:9 YouTube videos. Use it whenever the user asks for an ad, promo, teaser, trailer, feature or release video, a Short, a screen recording or GIF of Indagium for marketing, animated pictures for the README or user guide, or wants to change, re-record or extend an existing Indagium video, even if they only say "make a clip about the new filter".
---

# Indagium ad videos

The finished product is a small set of mp4 files the user can upload as they are. Everything on screen is the real app, drawn off screen by a recorder, so nothing opens on the user's desktop and none of their data can appear.

The scripts already contain twenty-two finished videos (`scripts/specs.js`) and the recordings they need (`scripts/jobs.txt`; `scripts/jobs-more.txt` for the six about freezes, rare bugs, other formats, saved set-up, old cases and small features; `scripts/jobs-stories.txt` for the six about AI tests, comparing, slow screens, text diagrams, release crashes and merged logs). Reuse and adapt them: a new Short is usually one or two new scenes plus a new cut, not a new pipeline.

| Read | When |
|---|---|
| `references/recording.md` | before writing or changing a scene in `promo/Scenes.kt`, or when a recording fails |
| `references/montage.md` | before writing or changing a video in `specs.js`, or its music; section 8 for website clips and pictures |

## Rules that came from the user

These are corrections the user has already had to make once.

- **Classic layout**: filters left, log in the middle, notes, AI or video on the right. Filters on top look bad. `classic()`, `deskVideo()` and `deskAi()` set it up.
- **Standard themes for normal recordings**: Tokyo Night and Light. Special (holiday) themes appear only in a part about special themes. Retro is a special theme, so it never gets its own step among the standard ones. Website clips and pictures are the exception: they use Sage Paper and Gruvbox, because the site keeps its green and cream look.
- **Show both light and dark** across a set, and mention themes and customisation somewhere.
- **The rich text editor** is the separate "Edit note" window, not the note card. **The PID filter** is the `pid` button beside a tag in the filter panel. For any feature you have not seen before, find the real control in the source or ask, rather than setting the state and calling it the feature.
- **No user data.** Only invented logs and the invented shop app (TideCart). Never open real logs, never launch the installed Indagium app, never point the recorder at the user's data folder.

## 1. Agree on the idea

For a clear request, choose and go; ask only if the subject itself is open. Then write the scenario as a short table: seconds, what is shown, the words on screen.

What works in this format:

- **The hook is the first 2 seconds**: a number or a problem ("212,480 log lines." / "One crash."), not a logo.
- **One idea per Short**, 20 to 28 s. A YouTube cut is 60 to 75 s; a tour is up to about 2.5 minutes, built from the Shorts' scenes and with chapters.
- **It must work without sound.** The words on screen tell the whole story, two short lines at a time, about 5 words.
- **Show the result, not the menu**: 212,480 lines become 13. Zoom in until the text is readable on a phone.
- **Cut on the beat.** The music is 120 BPM, so scene changes sit on whole or half seconds.
- **End with one call to action**: the benefit, "Free log viewer for Mac, Windows and Linux", indagium.com.
- Plain words. No claims against competitors, no invented quotes, users or ratings.

**Every number and claim must be true.** Take counts from the recording's log, never from the script you had in mind. Check that a feature exists in the version being advertised, and that what you show is in the Free edition or labelled. `grep -rn "override val premium" src/desktopMain/kotlin/com/indagium/ui/holiday` shows which special themes are paid. Leave the beer themes out: ad platforms restrict alcohol.

## 2. Prepare a work folder

Use a folder outside the repo whose real path starts with `/private/tmp` (the session scratchpad is right). The recorder refuses other places, which is what keeps it away from real app data.

```bash
.agents/skills/ad-videos-indagium/scripts/setup.sh <work>   # ~10 s; optional second argument: a tag or commit
<work>/build.sh                                             # ~1 min; compiles that export plus the recorder
```

Setup exports the committed code, so uncommitted work is not in the video. It needs macOS, Java 21, node, ffmpeg, python3 and Google Chrome; it names what is missing. Ask before installing anything.

If the build fails in `promo/*.kt`, the app's code has moved since the scenes were written. Fix the scene, both in the work folder and in the skill.

Edit `promo/Scenes.kt`, `specs.js` and `jobs.txt` in the work folder. Copy what is worth keeping back into the skill at the end, and tell the user.

## 3. Record

```bash
./rec.sh "issue D/issue"     # one scene into rec/D/issue
./recall.sh                  # everything in jobs.txt, about 3.5 min, 4 at a time
./recall.sh "F/(tag|like)"   # only the matching lines
```

Record only what the video needs. Every `FAIL` or `!!` line is a problem: open the log it names. `log/<name>.txt` has the frame number and position of each marked event, which the cut list uses. `./sheet.sh out.jpg 2 960 600 rec/B/anr/s*.jpg` puts them side by side. Look at the stills (`rec/<name>/s00.jpg` and on) before you cut: right layout, right theme, the feature visible, no half-loaded state.

## 4. Cut and score

Add the video to `VIDEOS` in `specs.js`, then preview before a full render:

```bash
./pv.sh filters 5x3 260 0.5,1.5,2.9,4.1     # those seconds as one picture, pv-filters.jpg
./make.sh filters                           # full render with music: out/filters.mp4, 30 s to 3 min
```

Look at the preview yourself, about two frames per scene, and check:

- the words fit, are readable at phone size and do not cover the thing they describe;
- outlines sit on their target and stay inside the card;
- **every claimed change is visible.** "Raised tabs" once looked the same as normal tabs, and rounder corners were too small to see until the camera zoomed in. Zoom in or drop the claim;
- no black edge where the camera leaves the recorded window.

To change a few seconds of a finished video, keep the rest exactly as it was: `./patch.sh <video> <finished.mp4> <from> <to>`. It keeps the old sound, so if a scene change or click moved, render the whole video.

## 5. Check

```bash
./chk.sh out/*.mp4        # size, 60 fps, loudness near -14 LUFS, peak below 0, no black or frozen parts
node clicks.mjs filters   # clicks on screen without a click sound (selecting text is a drag and needs none)
```

Then compare the words with `log/` once more, number by number. You cannot hear the music; say so when you deliver.

## 6. Deliver

Put the set in `temp_visuals_not_for_git/<Set-Name>/`, which Git ignores, unless the user names a place:

- the videos, numbered and named by content (`03-Short-Crash.mp4`); send them with `SendUserFile`;
- `Covers/`: one strong frame per video, taken with `ffmpeg -ss <t> -i <file> -frames:v 1`;
- `Upload-Texts.md`: title, description and tags, with chapters for the long one.

If a set already exists there, replace only the files you changed.

Tell the user plainly what is staged: the logs and the shop app are invented, the AI's answer and the dictated sentence are scripted (the AI scene shows the name "Demo model"), and the phone screen in the capture scene is a drawn demo app. Keep that line in the video description too.

Uploading and publishing are the user's to do. Finally delete the work folder and check that `git status` shows only what you meant to change.
