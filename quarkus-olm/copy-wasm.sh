#!/usr/bin/env bash
# Copie le .wasm produit par ../matrix-crypto-wasm dans les ressources de ce projet.
set -euo pipefail
cd "$(dirname "$0")"
SRC=../matrix-crypto-wasm/target/classes/wasm/crypto_wasm_jvm.wasm
[ -f "$SRC" ] || { echo "Absent : $SRC  ->  lancer d'abord : ./mvnw package -f matrix-crypto-wasm/pom.xml"; exit 1; }
mkdir -p src/main/resources/wasm
cp "$SRC" src/main/resources/wasm/crypto_wasm_jvm.wasm
ls -l src/main/resources/wasm/crypto_wasm_jvm.wasm
