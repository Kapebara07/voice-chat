#!/bin/sh
# Сборка нативных библиотек через zig: RNNOISE=папка MINIAUDIO=папка JNI=папка_include ./build.sh
set -e
cd "$(dirname "$0")"
R=$RNNOISE/src
SRC="$R/denoise.c $R/rnn.c $R/rnn_data.c $R/rnn_reader.c $R/pitch.c $R/kiss_fft.c $R/celt_lpc.c mvoice.c"
OUT=${OUT:-natives}
mkdir -p "$OUT"
b() { t=$1; o=$2; inc=$3; shift 3
  python3 -m ziglang cc -target $t -shared -O2 -s -fPIC -w -fno-sanitize=undefined -I"$RNNOISE/include" -I"$R" -I"$MINIAUDIO" -I"$JNI" -I"$inc" "$@" $EXTRA -o "$OUT/$o" $SRC -lm; }
b x86_64-linux-gnu.2.17 mvoice_linux_x64.so "$JNI/linux" -lpthread -ldl
[ -n "$ONLY_LINUX" ] && exit 0
b x86_64-windows-gnu mvoice_windows_x64.dll win -lole32
b aarch64-linux-gnu.2.17 mvoice_linux_arm64.so "$JNI/linux" -lpthread -ldl
b x86_64-macos mvoice_macos_x64.dylib "$JNI/linux" -DMVOICE_NO_AUDIO
b aarch64-macos mvoice_macos_arm64.dylib "$JNI/linux" -DMVOICE_NO_AUDIO
rm -f "$OUT"/*.pdb "$OUT"/*.lib
