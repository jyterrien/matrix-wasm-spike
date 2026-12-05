#!/usr/bin/env bash
# Compare plusieurs réglages d'optimisation du module Wasm : taille du .wasm, taille de l'exécutable natif,
# débit JVM et natif (via measure.sh). Chaque réglage reconstruit le wasm, puis le jar et l'exécutable natif
# (plusieurs minutes par réglage).
#
# Usage : ./experiment.sh                       # 4 réglages par défaut
#         ./experiment.sh "s none" "3 -O3"      # réglages : "<opt-level rustc> <options wasm-opt | none>"
# wasm-opt (paquet binaryen) est nécessaire pour les réglages autres que "none".
#
# IMPORTANT : "clean" avant chaque build Quarkus. quarkus-chicory écrit ses classes générées dans target/classes
# sans supprimer celles d'un build précédent, puis les embarque toutes : des classes périmées (issues d'un autre
# module Wasm) font échouer l'analyse native-image (« unresolved method »). Les résultats sont donc écrits
# hors de target/ (dans ./experiments-results) pour survivre au clean.
set -uo pipefail
cd "$(dirname "$0")"
MVNW=../mvnw
OUT=experiments-results
mkdir -p "$OUT"

configs=("$@")
[ ${#configs[@]} -eq 0 ] && configs=("s none" "s -Oz" "3 none" "3 -O3")

for cfg in "${configs[@]}"; do
  level=${cfg%% *}
  flags=${cfg#* }
  name="${level}_${flags//-/}"
  echo "=== $name : opt-level=$level, wasm-opt=$flags"

  $MVNW -q -f ../matrix-crypto-wasm/pom.xml package -DskipTests \
      -Dwasm.opt.level="$level" -Dwasm.opt.flags="$flags" || { echo "ECHEC build wasm ($name)"; continue; }
  ./copy-wasm.sh > /dev/null
  wasm_size=$(stat -c %s src/main/resources/wasm/crypto_wasm_jvm.wasm)

  { $MVNW -q clean package -DskipTests && $MVNW -q package -DskipTests -Dnative; } || { echo "ECHEC build Quarkus ($name)"; continue; }
  runner_size=$(stat -c %s target/*-runner)

  { echo "config=$name wasm_bytes=$wasm_size runner_bytes=$runner_size"; ./measure.sh; } | tee "$OUT/$name.txt"
done

echo
echo "Résultats bruts : $OUT/*.txt"
echo "Le dernier réglage reste installé. Pour revenir au défaut : ../mvnw package -f ../matrix-crypto-wasm/pom.xml puis ./copy-wasm.sh puis ../mvnw clean package"
