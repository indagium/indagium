#!/bin/zsh
# shots.sh <name>...: renders website pictures from shots.js into shots/<name>.png, 1600x1000
cd ${0:A:h}; mkdir -p shots; one(){ p=$(mktemp -d $PWD/chrome-s-XXXX); "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" --headless=new --user-data-dir=$p --no-first-run --disable-background-networking --hide-scrollbars --allow-file-access-from-files --window-size=1600,1000 --virtual-time-budget=4000 --screenshot=$PWD/shots/$1.png "file://$PWD/shots.html#$1" >/dev/null 2>&1; rm -rf $p; }
n=0; for v in "$@"; do one $v & (( ++n % 5 == 0 )) && wait; done; wait; ls shots
