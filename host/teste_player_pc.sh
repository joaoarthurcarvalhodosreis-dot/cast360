#!/usr/bin/env bash
# Testes no PC do Cast360 v1.1.0: resolvedor de player, HLS
# (playlist/AES-128/ao vivo/seek) e logica de atualizacao.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JDK="$ROOT/../cidade-livre-xbox360/android-toolchain/jdk17"
OUT="$(mktemp -d)"
"$JDK/bin/javac" -d "$OUT" \
  "$ROOT/android/java/com/cast360/app/PlayerResolver.java" \
  "$ROOT/android/java/com/cast360/app/HlsPlaylist.java" \
  "$ROOT/android/java/com/cast360/app/HlsFonte.java" \
  "$ROOT/android/java/com/cast360/app/Atualizacao.java" \
  "$ROOT/host/TestePlayerPc.java"
"$JDK/bin/java" -cp "$OUT" TestePlayerPc
