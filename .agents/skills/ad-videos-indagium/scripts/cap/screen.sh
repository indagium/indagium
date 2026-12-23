#!/bin/zsh
for a in "$@"; do case $a in --output=*) o=${a#--output=};; esac; done
python3 -c 'import time;print(int(time.time()*1000))' > "$INDAGIUM_VIDEO_START_TIME_FILE"
exec @FFMPEG@ -loglevel error -y -re -i @PHONE@ -c copy -flush_packets 1 -cluster_time_limit 200 "$o"
