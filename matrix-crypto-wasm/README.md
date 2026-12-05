# libmatrix_sdk_crypto_wasm (palier 2, amorce)

Même principe que `libmatrix_sdk_crypto_ffi` : la version du pom (`0.19.0-SNAPSHOT`) donne le tag
`matrix-sdk-crypto-0.19.0` de matrix-rust-sdk, cloné puis compilé par cargo, ici vers **wasm32-wasip1**.

```bash
mvn verify                  # clone, copie du crate wrapper, cargo build, contrôle des imports, tests Chicory
mvn test -Daot=true         # idem, en compilant le module en bytecode (peut être long)
mvn test -Dskip.rust=true   # rejoue les tests sans relancer cargo
mvn ... -Dwasm.lto=false    # build plus rapide / moins gourmand, module plus gros
```
Prérequis : rustc >= 1.96 (rust-version du workspace), `rustup`, git ; optionnels : binaryen (`wasm-opt`), wabt (`wasm-objdump`).
Le `.wasm` est embarqué dans le JAR : `/wasm/crypto_wasm_jvm.wasm`.

## Point d'attention n°1 : configuration non officielle
`matrix-sdk-common` refuse de compiler pour `wasm32` sans sa feature `js` (build.rs) et son code wasm appelle
`wasm_bindgen_futures`. Le crate wrapper active donc `matrix-sdk-common/js` (et **pas** `matrix-sdk-crypto/js`,
qui basculerait l'aléa sur JavaScript). Upstream ne vise que des hôtes JS : à chaque changement de tag, vérifier
que la build passe et que les imports restent WASI-only (l'étape `check-wasm-imports` du pom le fait si wabt est installé).

## État
Opérations exposées : `ping`, `machine_new`, `identity_keys`, `outgoing_requests`. Le store est en MÉMOIRE :
la persistance (trait `CryptoStore` via host functions Java) reste à faire, ainsi que la sérialisation complète
des requêtes sortantes, `receive_sync_changes`, `share_room_key`, `encrypt`, `decrypt`.
