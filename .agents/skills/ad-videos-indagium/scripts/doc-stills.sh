#!/bin/zsh
# doc-stills.sh <outdir>: the two still pictures of the user guide: window.webp (the window with its parts named, overview.html) and thread-map.webp. Needs the recordings U/move and U/threads.
cd ${0:A:h}; o=${1:A}; mkdir -p $o chrome-ov
"/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" --headless=new --user-data-dir=$PWD/chrome-ov --no-first-run --allow-file-access-from-files --hide-scrollbars --force-device-scale-factor=1.4 --window-size=1360,920 --screenshot=$PWD/ov.png file://$PWD/overview.html >/dev/null 2>&1; rm -rf chrome-ov
ffmpeg -nostdin -v error -y -i rec/U/threads/s01.jpg -vf "crop=iw*0.50:ih*0.46:iw*0.19:ih*0.05,scale=1440:-1" th.png && cwebp -quiet -q 86 ov.png -o $o/window.webp && cwebp -quiet -q 86 th.png -o $o/thread-map.webp && ls -l $o/window.webp $o/thread-map.webp | awk '{print $5,$9}'
