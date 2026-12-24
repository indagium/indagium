#!/bin/zsh
# recall.sh [pattern]: records every line of jobs.txt, or of the file named in JOBS (or those matching pattern), 4 at a time.
# cap runs in real time, so it goes first and alone; open needs the capture it saves.
cd ${0:A:h}; J=(${(f)"$(grep -vE '^(#|$)' ${JOBS:-jobs.txt} | grep -E -- "${1:-.}")"})
for j in ${(M)J:#cap *}; do ./rec.sh "$j"; done; R=(${J:#cap *}); (( $#R )) && printf '%s\0' $R | xargs -0 -n1 -P4 ./rec.sh
