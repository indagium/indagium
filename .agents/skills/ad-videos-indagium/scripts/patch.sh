#!/bin/zsh
# patch.sh <video> <finished.mp4> <from> <to>: re-renders only those whole seconds and swaps them in; the sound is copied unchanged
cd ${0:A:h}; v=$1; f=${2:A}; a=$(($3*60)); b=$(($4*60)); RANGE=$3-$4 node render.mjs $v part-$v 6 60 || exit 1
ffmpeg -nostdin -v error -y -i $f -framerate 60 -start_number $a -i part-$v/%05d.jpg -filter_complex "[1:v]scale=in_range=pc:out_range=tv:out_color_matrix=bt709,format=yuv420p,setsar=1,setpts=PTS-STARTPTS+$3/TB[n];[0:v][n]overlay=eof_action=pass:format=yuv420:enable='between(n,$a,$((b-1)))'[v]" -map "[v]" -map 0:a -c:a copy -c:v libx264 -preset medium -crf 16 -color_primaries bt709 -color_trc bt709 -colorspace bt709 -movflags +faststart out/$v-patched.mp4 && rm -rf part-$v && echo "out/$v-patched.mp4"
