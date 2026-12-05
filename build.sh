#!/usr/bin/env bash
# Build du module Wasm (cible wasm32-wasip1) + vérifications.
# Prérequis : rustup (cargo >= 1.85), optionnel : binaryen (wasm-opt), wabt (wasm-objdump), node >= 20.
set -euo pipefail
cd "$(dirname "$0")"

( cd rust
  rustup target add wasm32-wasip1
  cargo test                                          # logique Rust en natif
  cargo build --release --target wasm32-wasip1        # le module pour la JVM
)

WASM=rust/target/wasm32-wasip1/release/crypto_wasm_spike.wasm
if command -v wasm-opt >/dev/null; then                # optionnel : réduit encore la taille
  wasm-opt -Oz --enable-bulk-memory --enable-sign-ext --enable-mutable-globals --enable-nontrapping-float-to-int --enable-multivalue --enable-reference-types "$WASM" -o "$WASM.opt" && mv "$WASM.opt" "$WASM"
fi
ls -l "$WASM"
if command -v wasm-objdump >/dev/null; then
  echo "--- imports (attendu : uniquement wasi_snapshot_preview1.*)"; wasm-objdump -x -j Import "$WASM" | tail -n +5
fi
if command -v node >/dev/null; then
  node --no-warnings tools/check-wasm.mjs "$WASM"      # ABI + Megolm hors JVM
fi
# Copie du module pour le projet Quarkus (quarkus-chicory le compile en bytecode au build)
mkdir -p quarkus/src/main/resources/wasm
cp "$WASM" quarkus/src/main/resources/wasm/crypto_wasm_spike.wasm
echo "Étapes suivantes :"
echo "  mvn -f java/pom.xml test                       # paliers 0 et 1 (Chicory seul)"
echo "  mvn -f quarkus/pom.xml verify                  # Quarkus JVM (tests @QuarkusTest)"
echo "  mvn -f quarkus/pom.xml package -Dnative [-Dquarkus.native.container-build=true]"
echo "  quarkus/measure.sh                             # démarrage / mémoire / débit"
