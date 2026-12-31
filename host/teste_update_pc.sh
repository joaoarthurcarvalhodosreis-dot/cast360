#!/usr/bin/env bash
# Teste no PC do atualizador do Xbox: update.h + sha256 + BearSSL
# autoteste (HOST_TEST, sem rede). A lista de fontes BearSSL vem
# do Makefile (mesma do XEX).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$(mktemp -d)"
BEARSSL=$(sed -n '/^BEARSSL_SRC/,/^TITLE_SRC/p' "$ROOT/Makefile" \
  | grep -o 'src/bearssl/[^ ]*\.c' | sed "s|^|$ROOT/|")
OBJS=""
for f in $BEARSSL; do
  o="$OUT/$(echo "$f" | md5sum | cut -c1-12).o"
  gcc -O1 -I"$ROOT/src/bearssl/inc" -I"$ROOT/src/bearssl/src" \
    -c "$f" -o "$o"
  OBJS="$OBJS $o"
done
g++ -O1 -DHOST_TEST -I"$ROOT/src/bearssl/inc" -I"$ROOT/src/bearssl/src" \
  -o "$OUT/teste_update_pc" \
  "$ROOT/host/teste_update_pc.cpp" \
  "$ROOT/src/upd_xbox.cpp" \
  $OBJS
"$OUT/teste_update_pc"
