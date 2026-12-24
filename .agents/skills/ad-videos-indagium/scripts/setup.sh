#!/bin/zsh
# setup.sh <work folder> [git ref]: copies the tools, exports the app at that ref (default HEAD) and writes the invented logs.
# The export keeps the repo's own build folder and the user's uncommitted work out of it.
set -e; K=${0:A:h}; R=$(git -C $K rev-parse --show-toplevel); W=${1:?work folder}; REF=${2:-HEAD}
for t in node ffmpeg ffprobe python3; do command -v $t >/dev/null || { echo "missing: $t"; exit 1; }; done
[[ -d "/Applications/Google Chrome.app" ]] || { echo "missing: Google Chrome"; exit 1; }
[[ ${W:A} == ${R:A}/* ]] && { echo "use a work folder outside the repo"; exit 1; }
mkdir -p $W/{src,data/cap,data/lab,out,rec,log,run,home}; W=${W:A}
cp -R $K/. $W/; cp $R/icons/indagium.png $W/icon.png
rm -rf $W/src; mkdir $W/src; git -C $R archive $REF | tar -x -C $W/src; [[ -f $R/local.properties ]] && cp $R/local.properties $W/src/
cd $W; cp cap/shop_log.py data/cap/; cp lab/adb lab/lab.html data/lab/; sed "s#@FFMPEG@#$(command -v ffmpeg)#;s#@PHONE@#$W/data/cap/phone.mp4#" cap/screen.sh > data/cap/screen.sh; chmod +x *.sh data/cap/screen.sh
./phones.sh; node genlog.mjs data/shop.log; node genfold.mjs data/upload.log; node gendata.mjs
node render.mjs phone phone-frames 4 30; ffmpeg -nostdin -v error -y -framerate 30 -i phone-frames/%05d.jpg -c:v libx264 -g 15 -bf 0 -crf 16 -pix_fmt yuv420p data/cap/phone.mp4; rm -rf phone-frames
B=data/br; mkdir -p $B/FS/data/anr; cp data/shop.log $B/logcat.txt; sed -n 1,5000p data/tidecart.log > $B/logcat-previous.txt; cp data/cap/phone.mp4 $B/screen_recording.mp4
printf -- '----- pid 18342 at 2026-06-18 14:02:40 -----\nCmd line: app.tidecart\n"main" prio=5 tid=1 Blocked\n  at app.tidecart.cart.Cart.load(Cart.kt:51)\n' > $B/FS/data/anr/anr_2026-06-18.txt
(cd $B && rm -f ../bugreport-tidecart.zip && zip -qr ../bugreport-tidecart.zip .)
echo "ready: $W (app at $(git -C $R rev-parse --short $REF))"
