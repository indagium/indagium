#!/bin/zsh
# rec.sh "<scene> <output> [-Dprops]": records one scene into rec/<output>; positions go to log/
S=${0:A:h}; set -- ${=1}; n=$1; o=$2; shift 2; mkdir -p $S/home $S/run $S/log; D=$(mktemp -d $S/appdata-XXXXXX); L=$S/log/${o//\//-}.txt; cd $S/run
$(/usr/libexec/java_home -v 21)/bin/java -Xmx3g -Djava.awt.headless=true --add-opens java.desktop/java.awt=ALL-UNNAMED -Duser.home=$S/home -Dindagium.edition=free -Dp.data=$S/data -Dp.out=$o "$@" \
  -cp "$(cat $S/cp.txt)" com.indagium.promo.PromoKt $D $S/data $S/rec $n > $L 2>&1; c=$?; rm -rf $D
m=$(grep -E "^(!!|LATE)|WATCHDOG|Exception in|IllegalState|NoSuchElement" $L | grep -v "cart=7F3A" | head -4); [[ $c == 0 && -f $S/rec/$o/meta.json ]] && echo "ok   $o  $(tail -1 $L)" || echo "FAIL $o (exit $c), see $L"; [[ -n $m ]] && echo "     $m"; exit $c
