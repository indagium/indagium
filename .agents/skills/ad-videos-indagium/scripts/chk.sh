#!/bin/zsh
# chk.sh <file.mp4>...: size, frame rate, frames, loudness, and any black or frozen part (nothing after the last | is good)
for f in "$@"; do
i=$(ffprobe -v error -select_streams v -show_entries stream=width,height,r_frame_rate,nb_frames -of csv=p=0 $f)
l=$(ffmpeg -nostdin -hide_banner -nostats -i $f -vn -af ebur128=peak=true -f null - 2>&1 | grep -E "^ +(I|Peak):" | tail -2 | tr -s ' ' | tr '\n' ' ')
b=$(ffmpeg -nostdin -hide_banner -nostats -i $f -an -vf "scale=320:-1,blackdetect=d=0.15:pix_th=0.05,freezedetect=n=-60dB:d=1.2" -f null - 2>&1 | grep -oE "black_start[^ ]*|freeze_start: [0-9.]+|freeze_duration: [0-9.]+" | tr '\n' ' ')
echo "${f:t} | $i | $l | $b"; done
