#!/bin/zsh
# pv.sh <video> <columns>x<rows> <tile width> <t1,t2,...>: preview frames at those seconds as one picture, pv-<video>.jpg
cd ${0:A:h}; node render.mjs $1 pvf-$1 2 60 $4 && ffmpeg -nostdin -v error -y -framerate 1 -i pvf-$1/%05d.jpg -vf "scale=$3:-1,tile=$2:padding=6" -frames:v 1 pv-$1.jpg; rm -rf pvf-$1
