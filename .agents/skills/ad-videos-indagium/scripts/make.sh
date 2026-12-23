#!/bin/zsh
# make.sh <video>...: renders, scores and encodes videos from specs.js into out/
cd ${0:A:h}; for v in "$@"; do d=$(node -p "require('./specs.js').VIDEOS['$v'].dur") || exit 1
node music.mjs $v out/$v.wav & m=$!; node render.mjs $v full-$v 6 60 || { kill $m; exit 1; }; wait $m || exit 1
ffmpeg -nostdin -v error -y -framerate 60 -i full-$v/%05d.jpg -i out/$v.wav -vf "scale=in_range=pc:out_range=tv:out_color_matrix=bt709,format=yuv420p" -af "loudnorm=I=-14:TP=-1.2:LRA=9,aresample=48000" -c:v libx264 -preset medium -crf 17 -color_primaries bt709 -color_trc bt709 -colorspace bt709 -c:a aac -b:a 256k -movflags +faststart -t $d out/$v.mp4 || exit 1
rm -rf full-$v; echo "out/$v.mp4"; done
