#!/bin/zsh
# doc.sh <outdir> <video|file.mp4=name>...: clips for GitHub Markdown, which plays animated WebP but no committed mp4. Renders doc-* cuts from specs.js, or converts a finished mp4, to <outdir>/<name>.webp at 12 fps. Q=<quality>, default 34: log text stays sharp.
cd ${0:A:h}; o=${1:A}; shift; mkdir -p $o
for v in "$@"; do rm -rf doc-tmp; t=0; if [[ $v == *=* ]]; then t=6; n=${v#*=}; mkdir doc-tmp; ffmpeg -nostdin -v error -i ${v%%=*} -vf "fps=12,scale='min(1280,iw)':-2:flags=lanczos" -q:v 1 doc-tmp/%05d.jpg || exit 1; else n=${v#doc-}; node render.mjs $v doc-tmp 3 12 || exit 1; fi
node anim.mjs doc-tmp $o/$n.webp 12 ${Q:-34} ${T:-$t} || exit 1; echo "  $n"; done; rm -rf doc-tmp
