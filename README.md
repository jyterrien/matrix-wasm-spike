# Chiffrement de bout en bout (E2EE) Matrix pour la lib Tchap : implémentations Wasm

Ce projet fournit le chiffrement Olm / Megolm à la lib Matrix de Tchap (`matrix-client-api`, `matrix-transport-api`, `matrix-client-core`, extension Quarkus).
Il exécute **`matrix-sdk-crypto`** (Rust, la bibliothèque officielle Matrix) compilé en **WebAssembly** dans **Chicory** (runtime Wasm en Java pur) :
un seul artefact Java, sans bibliothèque native à livrer par plateforme.

> **Si vous revenez après une pause** : lisez §1 (où on en est), puis `TODO.md`. Pour construire : §4 (outils) puis §5 (commandes).

## 1. Où on en est (6 décembre 2026)

- **Fait et validé** : l'API (`api-additions/`, copiée dans vos modules API), l'hôte Java commun (`matrix-crypto-wasm-host`) et la variante JVM (`matrix-crypto-wasm-jvm`).
  `./mvnw verify` passe (2 décembre) : 4 tests, dont un test de bout en bout **dans Chicory** (Alice chiffre, Bob déchiffre, un membre parti ne lit plus les messages suivants).
- **Mesuré dans Chicory** (5 décembre, salon de 10 membres) : déchiffrement ≈ 7 ms, envoi courant ≈ 6 ms, premier envoi ≈ 16 ms par appareil nouveau, démarrage ≈ 160 ms.
- **En cours** : branchement dans `matrix-client-core`, l'extension Quarkus et le bot `quarkus-tchap-bot` (autre dépôt). Pas encore validé sur un vrai homeserver.
- **Pas encore fait** : store persistant (l'identité de l'appareil est perdue à chaque arrêt), variante `-native`, variante binding FFI, vérification des appareils / cross-signing,
  sauvegarde de clés, médias chiffrés.
- **Condition de validation actuelle** (store en mémoire) : `quarkus.tchap.auth.mode=password` avec `auth.store=memory`. Le mode `token` n'est pas valable avant le store persistant.

## 2. Comment ça marche

```
BUILD  (module -jvm : ./mvnw verify)
  matrix-rust-sdk (tag matrix-sdk-crypto-0.19.0, cloné dans target/)
     + patch  matrix-sdk-common-wasi.patch
     + crate  tchap-crypto-wasm   (matrix-crypto-wasm-host/src/main/rust)
        │  cargo build --target wasm32-wasip1        (opt-level s, LTO, panic=abort)
        ▼
     tchap_crypto_wasm.wasm                          (≈ 2,5 Mo après wasm-opt -Oz)
        ├─ wasm-opt -Oz ───────────► module optimisé
        ├─ wasm-objdump (si présent) ► contrôle : imports WASI uniquement
        └─ chicory-compiler-maven-plugin ► classes Java (CryptoWasmModule) dans le jar

EXÉCUTION
  application ──► CryptoService  (WasmJvmCryptoService, trouvé par ServiceLoader)
                    │  un thread dédié « tchap-crypto » ; opérations réseau mises en file
                    ▼
                  ChicoryInvoker ──── JSON ────► module Wasm (OlmMachine, store en mémoire)
                    ▲
        MatrixRequestExecutor (fourni par le core : jeton courant, renouvellement, rejeu)
```

Le module Wasm n'expose que trois fonctions (`alloc`, `dealloc`, `invoke(opération, requête JSON) → réponse JSON`) ; la réponse est `{"ok":true,"data":…}` ou
`{"ok":false,"error":"…","code":"…"}`. Opérations : `machine_new`, `identity_keys`, `receive_sync`, `outgoing_requests`, `mark_request_as_sent`, `update_tracked_users`,
`get_missing_sessions`, `share_room_key`, `discard_room_key`, `encrypt`, `decrypt`. Les requêtes sortantes sont rendues prêtes à envoyer (`method`, `path`, `body`) ; le jeton n'entre jamais dans le module.

## 3. Contenu du dépôt

| Dossier / fichier | Rôle | Statut |
|---|---|---|
| `pom.xml` | parent et agrégateur : versions, groupe `fr.gouv.tchap`, tag Rust `matrix-rust.tag` | actif |
| `matrix-crypto-wasm-host/` | hôte Java commun (`WasmCryptoService`, `ChicoryInvoker`), test de bout en bout abstrait et faux homeserver, sources du crate Rust (`src/main/rust/tchap-crypto-wasm`), patch (`src/main/rust/patches`), `tools/e2e-node.mjs` | actif |
| `matrix-crypto-wasm-jvm/` | variante JVM : Rust → Wasm, précompilation, `WasmJvmCryptoService`, tests | actif |
| `api-additions/` | sources de l'API (`CryptoService`, `CryptoContext`, `CryptoStateStore`, `DecryptionResult`, `MatrixRequestExecutor`, `CryptoException`) | copiées dans vos modules API ; cette copie n'est plus la référence |
| `notes/` | décisions et état (voir §9) | actif |
| `TODO.md` | travail restant | actif |
| `tools/check-prereqs.sh` | vérifie les outils (§4) | actif |
| `tools/check-tree.sh`, `MANIFEST.txt` | comparent le dossier au dernier zip reçu | inutiles sous git |
| `build.sh`, `rust/`, `java/`, `quarkus/`, `tools/check-wasm.mjs` | essai préliminaire n° 1 (vodozemac, Megolm) | archivable (tag `spikes-wasm`) |
| `matrix-crypto-wasm/`, `quarkus-olm/` | essai préliminaire n° 2 (OlmMachine, mesures en natif) | archivable (tag `spikes-wasm`) |

## 4. Prérequis (outils)

Vérification automatique : **`tools/check-prereqs.sh`** (dit ce qui manque et comment corriger).

| Outil | Version | Obligatoire | Sert à |
|---|---|---|---|
| **JDK** | 17 ou plus (testé : 21 et 25) | oui | compiler et exécuter ; un simple JRE ne suffit pas (`javac` requis) |
| **Maven** | via `./mvnw` (wrapper, à la racine du dépôt, non fourni par le zip) | oui | build |
| **git** | récent | oui | clone de `matrix-rust-sdk` et `git apply` du patch |
| **rustup + cargo + rustc** | rustc **≥ 1.96** (vérifié : `rust-version` du workspace au tag 0.19.0) | oui | compiler le crate en Wasm ; le build lance `rustup target add wasm32-wasip1` lui-même |
| **binaryen** (`wasm-opt`) | testé : `version_132` | non en développement, **oui pour une release** | réduit le module (≈ 19 % mesuré sur l'essai n° 2) ; `-Dwasm.opt.required=true` fait échouer le build s'il manque |
| **wabt** (`wasm-objdump`) | toute version récente | non | contrôle « imports WASI uniquement » pendant le build (sinon sauté, l'instanciation Chicory vérifie quand même) |
| **Node.js** | ≥ 20 (testé : 22) | non | tests hors JVM : `NodeEndToEndTest`, `matrix-crypto-wasm-host/tools/e2e-node.mjs` |
| **podman ou docker** | récent | non | seulement les builds natifs (essais `quarkus-olm`, future variante `-native`) : image Mandrel `quay.io/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-21` |

**Installer Rust** : `curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh`.

**Installer binaryen sans droits root** (le paquet `apt` peut manquer ou être ancien) :
```bash
curl -L -o /tmp/binaryen.tgz https://github.com/WebAssembly/binaryen/releases/download/version_132/binaryen-version_132-x86_64-linux.tar.gz
mkdir -p ~/.local/bin && tar -xzf /tmp/binaryen.tgz -C /tmp binaryen-version_132/bin/wasm-opt \
  && cp /tmp/binaryen-version_132/bin/wasm-opt ~/.local/bin/ && wasm-opt --version
```
**wabt** : paquet `wabt` de la distribution, ou binaire des releases GitHub de WebAssembly/wabt.

**Réseau** : Maven Central, crates.io, github.com (clone et releases), static.rust-lang.org (rustup).
**Ressources** : `export MAVEN_OPTS=-Xmx4g` conseillé (ou `-Xmx4g` seul dans `.mvn/jvm.config`, jamais une ligne `MAVEN_OPTS=…` : Maven échoue alors avec `ClassNotFoundException`).
Le dossier `matrix-crypto-wasm-jvm/target/` contient le dépôt cloné et le cache cargo (plusieurs Go) ; le premier build télécharge et compile des centaines de crates (plusieurs minutes),
les suivants prennent environ 25 s (mesuré : 25 à 38 s).

## 5. Commandes courantes

```bash
tools/check-prereqs.sh                                   # outils présents et versions
./mvnw verify                                            # build et tests : hôte, puis variante JVM
./mvnw verify -Dwasm.opt.required=true                   # build de RELEASE : échec si wasm-opt est absent
./mvnw verify -pl matrix-crypto-wasm-jvm -am -Dtchap.bench=true [-Dtchap.bench.members=10] [-Dtchap.bench.messages=100]   # mesures (affiche [bench] …)
./mvnw verify -Dskip.rust=true                           # rejoue Java et tests sans relancer cargo
./mvnw verify -Dwasm.lto=false                           # build plus rapide et moins gourmand, module plus gros
node matrix-crypto-wasm-host/tools/e2e-node.mjs matrix-crypto-wasm-jvm/target/matrix-rust-sdk/target/wasm32-wasip1/release/tchap_crypto_wasm.wasm   # test hors JVM
```
Le jar est `matrix-crypto-wasm-jvm/target/matrix-crypto-wasm-jvm-0.1.0-SNAPSHOT.jar`. Le module Wasm est dans `matrix-crypto-wasm-jvm/target/matrix-rust-sdk/target/wasm32-wasip1/release/`.
**Ne pas lancer `clean` sur `matrix-crypto-wasm-jvm`** sans raison : il supprime le dépôt cloné et le cache cargo (nouveau clonage et recompilation complète).

## 6. Réglages du build (propriétés Maven, `-Dpropriété=valeur`)

| Propriété | Défaut | Effet |
|---|---|---|
| `wasm.opt.level` | `s` | niveau d'optimisation de rustc (`s` : taille ; `3` : vitesse, plus gros ; retenu pour la JVM : `s`) |
| `wasm.opt.flags` | `-Oz` | options de `wasm-opt` ; `none` pour ne pas l'utiliser |
| `wasm.opt.features` | liste explicite | fonctionnalités Wasm passées à `wasm-opt` (voir §7, ne jamais utiliser « all features ») |
| `wasm.opt.required` | `false` | `true` : le build échoue si `wasm-opt` est absent ou échoue (releases reproductibles) |
| `wasm.lto` | `true` | LTO : module plus petit, build plus long et plus gourmand |
| `skip.rust` | `false` | `true` : ne relance ni clone, ni patch, ni cargo |
| `matrix-rust.tag` | `matrix-sdk-crypto-0.19.0` | version de `matrix-sdk-crypto` (dans `pom.xml`) |
| `tchap.groupId`, `tchap.matrix.version` | `fr.gouv.tchap`, `0.1.0-SNAPSHOT` | coordonnées de `matrix-client-api` et `matrix-transport-api` |
| `tchap.bench`, `tchap.bench.members`, `tchap.bench.messages` | `false`, 10, 100 | test de mesure (désactivé par défaut) |
| `tchap.wasm.node` | absent | chemin d'un `.wasm` pour `NodeEndToEndTest` (ignoré sinon) |

## 7. Décisions et pièges (à ne pas redécouvrir)

1. **`matrix-sdk-common` exige sa feature `js`** pour compiler vers une cible wasm : elle est activée sur ce crate **seulement**. Ne jamais activer `matrix-sdk-crypto/js` : elle bascule l'aléa sur JavaScript. Configuration non officielle.
2. **Patch `matrix-sdk-common-wasi.patch`** : sous WASI, `spawn`, `timeout` et `sleep` appelaient JavaScript et plantaient (trappe) dès `get_missing_sessions`, le partage de clé ou le traitement de `keys/query`.
   Le patch remplace `spawn` par une tâche avancée quand son résultat est attendu, `timeout` par un seul sondage, `sleep` par un no-op. À revérifier à chaque nouveau tag (§8).
3. **Ordre obligatoire avant de chiffrer** (fait par `WasmCryptoService.prepareRoom`) : `update_tracked_users`, exécuter les requêtes (`keys/query`), `get_missing_sessions`, `share_room_key`, puis `encrypt`.
   `encrypt` sans clé partagée provoque une trappe Wasm ; après une trappe le service passe en état `broken` et doit être recréé.
4. **`wasm-opt` : jamais l'option « all features »** : un binaryen récent écrit alors un encodage expérimental des imports et le module devient invalide. Les fonctionnalités sont listées explicitement,
   car le profil release supprime la section `target_features`.
5. **Réglages retenus pour la JVM** : `opt-level=s` + `wasm-opt -Oz`. Le drapeau JVM `-XX:-DontCompileHugeMethods` n'apporte rien (mesuré) : ne pas l'utiliser. Ne pas pré-déclarer `interpretedFunctions` :
   les index (12 et 1070 aujourd'hui) changent à chaque build ; le niveau `WARN` signale toute nouvelle fonction trop grosse.
6. **Variante native (à venir)** : `opt-level=3` a donné environ −28 % de temps en natif (essai n° 2). Avec `quarkus-chicory`, faire `clean` quand le `.wasm` change (classes générées périmées embarquées dans l'image).
7. **Store crypto en mémoire** : voir la condition de validation (§1). Un message reçu avant un redémarrage n'est plus déchiffrable après.
8. **Java 25** : avertissements `org.jboss.threads` dans les essais Quarkus ; sans conséquence.

## 8. Passer à une nouvelle version de `matrix-sdk-crypto`

1. Modifier `matrix-rust.tag` dans `pom.xml`. Tags disponibles : `git ls-remote --tags https://github.com/matrix-org/matrix-rust-sdk | grep matrix-sdk-crypto-`.
2. **Supprimer le clone** `rm -rf matrix-crypto-wasm-jvm/target/matrix-rust-sdk` : sinon le build répond « déjà présent, skip clone » et garde l'ancienne version.
3. `./mvnw verify -Dwasm.opt.required=true`, puis traiter dans l'ordre : le patch ne s'applique plus (adapter les trois fichiers de `matrix-sdk-common`) ;
   le crate ne compile plus (se caler sur `bindings/matrix-sdk-crypto-ffi/src/machine.rs` du même tag) ; imports non WASI ; nouveaux avertissements « interpreted mode ».
4. Chercher de nouveaux appels JavaScript non patchés : `grep -rn "gloo\|wasm_bindgen\|js_sys" crates/matrix-sdk-crypto/src crates/matrix-sdk-common/src` dans le clone.
5. Relancer les mesures (§5) et comparer à `notes/etape2-integration.md`.

## 9. Documentation et suivi

| Fichier | Contenu |
|---|---|
| `TODO.md` | ce qui reste à faire, dans l'ordre |
| `notes/architecture-modules-crypto.md` | modules, API, schéma commun avec Vert.x et les magasins, configuration `crypto.*`, règles de démarrage |
| `notes/etape2-integration.md` | ce qui est livré, comment brancher le bot (4 accroches), mesures Chicory, limites |
| `notes/essais-preliminaires.md` | ancien README : commandes et résultats des deux essais préliminaires |
| `notes/evaluer-reponse-graalwasm.md` | réponse GraalWasm à évaluer plus tard, avec grille |

## 10. Historique des essais (résumé des mesures)

- **Essai n° 1** (vodozemac, Megolm, module de 331 Ko) : Chicory en AOT ≈ 12× plus rapide que l'interpréteur (121 ms → 10,5 ms par aller-retour de 2 Ko) ; Quarkus natif OK, ≈ 4,6 ms, comme la JVM.
- **Essai n° 2** (`OlmMachine`, module de 1,2 Mo) : Quarkus natif : image ≈ 78 Mo, démarrage ≈ 14 ms, 71 à 111 Mo de mémoire ; en natif la crypto répétée est 2 à 4× plus lente qu'en JVM ;
  `opt-level=3` ≈ −28 % en natif ; `wasm-opt -Oz` ≈ −19 % de taille du module ; le drapeau `-XX:-DontCompileHugeMethods` ne sert à rien.
