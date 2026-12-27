#!/bin/sh
# Build: ./build.sh path/to/Mindustry.jar  ->  build/VoiceChat.jar
set -e
cd "$(dirname "$0")"
rm -rf build && mkdir -p build/classes/natives
javac --release 8 -g:none -nowarn -encoding UTF-8 -cp "$1:libs/concentus.jar" -d build/classes $(find src -name '*.java')
(cd build/classes && jar xf ../../libs/concentus.jar)
cp native/natives/* build/classes/natives/
cp -r assets/* licenses mod.hjson build/classes/
(cd build/classes && jar --create --no-manifest --file ../VoiceChat.jar .)
