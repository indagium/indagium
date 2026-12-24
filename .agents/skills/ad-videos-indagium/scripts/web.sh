#!/bin/zsh
# web.sh <video>...: renders silent website loops from specs.js into out/<video>.mp4, with the last frame as out/<video>.webp
cd ${0:A:h}; for v in "$@"; do node render.mjs $v full-$v 3 30 || exit 1
ffmpeg -nostdin -v error -y -framerate 30 -i full-$v/%05d.jpg -vf "scale=in_range=pc:out_range=tv:out_color_matrix=bt709,format=yuv420p" -an -c:v libx264 -preset slower -crf 25 -color_primaries bt709 -color_trc bt709 -colorspace bt709 -movflags +faststart out/$v.mp4 || exit 1
l=$(ls full-$v | tail -1); ffmpeg -nostdin -v error -y -i full-$v/$l full-$v/l.png; cwebp -quiet -q 84 full-$v/l.png -o out/$v.webp; rm -rf full-$v; echo "out/$v.mp4 $(stat -f %z out/$v.mp4)"; done
