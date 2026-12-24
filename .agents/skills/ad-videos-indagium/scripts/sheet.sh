#!/bin/bash
# sheet.sh <out.jpg> <columns> <width> <height> files...: pictures side by side
o=$1; c=$2; w=$3; h=$4; shift 4; d=$(mktemp -d); n=0; for f in "$@"; do ffmpeg -nostdin -y -v error -i "$f" -vf "scale=$w:$h:force_original_aspect_ratio=decrease,pad=$w:$h" $d/$(printf %03d $n).png; n=$((n+1)); done
ffmpeg -nostdin -y -v error -i $d/%03d.png -vf "tile=${c}x$(((n+c-1)/c)):padding=6:color=red" -frames:v 1 "$o"; rm -rf $d
