#!/bin/zsh
# build.sh: compiles the app export and the recorder (promo/*.kt) together
export ADWORK=${0:A:h}; cd $ADWORK/src || exit 1
./gradlew --no-daemon -I $ADWORK/init.gradle promoClasspath -q > $ADWORK/log/gradle.txt 2>&1 || { grep "^e:" $ADWORK/log/gradle.txt || tail -15 $ADWORK/log/gradle.txt; exit 1; }
echo "compiled"
