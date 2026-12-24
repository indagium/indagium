#!/bin/zsh
# Draws the invented phone's screens with the current time in the status bar, so they match the log rows.
cd "${0:A:h}/data/lab"; sed "s/14:21/$(date +%H:%M)/g" lab.html > now.html
for s in desk s0 s1 cart empty; do "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" --headless=new --disable-gpu --user-data-dir="$PWD/.chrome-$s" --hide-scrollbars --force-device-scale-factor=2 --window-size=540,1200 --screenshot="$PWD/$s.png" "file://$PWD/now.html#$s" 2>/dev/null & done; wait; rm -rf .chrome-* now.html
