# Spike Wasm → JVM : paliers 0 et 1, puis Quarkus (JVM et natif)

Objectif : valider la chaîne **Rust → `wasm32-wasip1` → Chicory** pour la crypto Matrix.

- **Palier 0** : appel d'une fonction Wasm, échange JSON via la mémoire, aléa WASI (`random_get`).
- **Palier 1** : vodozemac (Megolm) : création de sessions, chiffrement / déchiffrement.

Les tests Java tournent en mode interpréteur **et** en mode AOT (Wasm compilé en bytecode JVM).

## Utilisation

```bash
./build.sh                   # cargo test + build wasm32-wasip1 + contrôle hors JVM (Node)
mvn -f java/pom.xml test     # paliers 0 et 1 dans Chicory (interpréteur puis AOT)
```
Autre chemin de module : `mvn -f java/pom.xml test -Dwasm.path=/chemin/module.wasm`.

## Contenu

| Chemin | Rôle |
|---|---|
| `rust/src/lib.rs` | ABI C : `add`, `alloc`, `dealloc`, `invoke(op, json)` + opérations Megolm |
| `java/src/main/java/spike/WasmCrypto.java` | Hôte Chicory : WASI, `_initialize`, marshalling JSON |
| `java/src/test/java/spike/Palier{0,1}Test.java` | Tests (interpréteur / AOT) |
| `tools/check-wasm.mjs` | Contrôle du `.wasm` sans JVM : imports, exports, ABI, roundtrip |

## À regarder en priorité au premier build

1. **Les imports du module** : seuls `wasi_snapshot_preview1.*` sont acceptables. Un import `__wbindgen_*` ou `wbg`
   signale une dépendance à un hôte JavaScript (le script Node échoue dans ce cas).
2. **La taille** du `.wasm` et le **temps de build AOT** (le test de volume affiche ms/aller-retour).
3. Si Chicory refuse une instruction : noter laquelle, c'est une information pour le palier 2.

## Suite (palier 2)

Ajouter `matrix-sdk-crypto` (`OlmMachine`, store en mémoire) dans le même wrapper, puis un store persistant
via host functions Java. En production : compilation AOT au build avec l'extension `quarkus-chicory`
plutôt qu'à l'exécution.

## Projet Quarkus (`quarkus/`) : le test « natif »

Objectif : voir si le module Wasm est exploitable dans une appli Quarkus **en JVM et en exécutable natif**,
avec l'extension `quarkus-chicory` (Wasm → bytecode Java généré **au build**, module embarqué dans l'exécutable).

```bash
./build.sh                                   # produit le .wasm et le copie dans quarkus/src/main/resources/wasm/
mvn -f quarkus/pom.xml verify                # 1) JVM : tests @QuarkusTest
mvn -f quarkus/pom.xml package               #    jar pour la mesure
mvn -f quarkus/pom.xml package -Dnative      # 2) natif (GraalVM/Mandrel local)  ...
mvn -f quarkus/pom.xml package -Dnative -Dquarkus.native.container-build=true   # ... ou build en conteneur
mvn -f quarkus/pom.xml verify -Dnative       #    + CryptoResourceIT contre l'exécutable natif
quarkus/measure.sh                           # démarrage, RSS, ms/aller-retour (JVM puis natif)
```

Versions volontairement figées sur celles de l'extension (Quarkus 3.30.6, Chicory 1.6.1, quarkus-chicory 0.0.1).
Endpoints : `/crypto/info`, `/crypto/ping`, `/crypto/roundtrip?text=…`, `/crypto/bench?n=300&warmup=100&size=2000`.

À surveiller : (1) durée et mémoire du build (génération du bytecode : si besoin `MAVEN_OPTS=-Xmx4g`),
(2) avertissements « interpreter fallback » (fonctions trop grosses, donc lentes), (3) échec du `native-image`
(reflection / ressources), (4) écart de débit JVM vs natif dans `measure.sh`.

## Palier 2 (amorce) : `matrix-crypto-wasm/`

Projet Maven calqué sur `libmatrix_sdk_crypto_ffi` : clone de matrix-rust-sdk au tag `matrix-sdk-crypto-<version du pom>`,
copie d'un petit crate wrapper dans le workspace, `cargo build --target wasm32-wasip1`, contrôle des imports,
`.wasm` embarqué dans le JAR, tests Chicory. Voir `matrix-crypto-wasm/README.md` (notamment le point d'attention
sur la feature `js` de `matrix-sdk-common`).

## `quarkus-olm/` : le module OlmMachine (1,2 Mo) en Quarkus JVM et natif

Même principe que `quarkus/`, mais avec le `.wasm` de `matrix-crypto-wasm` (OlmMachine de matrix-sdk-crypto) :

```bash
./mvnw package -f matrix-crypto-wasm/pom.xml            # produit le .wasm
quarkus-olm/copy-wasm.sh                                 # le copie dans quarkus-olm/src/main/resources/wasm/
./mvnw verify  -f quarkus-olm/pom.xml                    # JVM : @QuarkusTest
./mvnw package -f quarkus-olm/pom.xml                    # jar pour la mesure
./mvnw package -f quarkus-olm/pom.xml -Dnative           # natif (ajouter -Dquarkus.native.container-build=true si besoin)
./mvnw verify  -f quarkus-olm/pom.xml -Dnative           # + OlmResourceIT contre l'exécutable natif
quarkus-olm/measure.sh                                   # démarrage, RSS, ms par OlmMachine créée
```
Endpoints : `/olm/info`, `/olm/machine?user=@alice:example.org&device=D1`, `/olm/bench?n=50&warmup=20`.
À surveiller : durée/mémoire de génération du bytecode (`MAVEN_OPTS=-Xmx4g` au besoin), avertissements de repli sur
l'interpréteur, taille de l'exécutable (comparer au `runner.jar` de `quarkus/`), temps de création d'une machine.

## Suite : opérations Olm répétées (bench représentatif du palier 2)

Le wrapper `matrix-crypto-wasm` expose en plus, au niveau vodozemac (pas encore via `OlmMachine`) :
`olm_session_bench` (conversations Olm complètes : comptes, session, premier message PreKey, messages en alternance)
et `olm_fanout_prepare` / `olm_fanout_run` (équivalent d'un partage de clé de salon : une session sortante + un
chiffrement par appareil). Endpoints de `quarkus-olm` : `/olm/conversations` et `/olm/fanout` ; `measure.sh` les appelle.
Référence hors JVM (Node/V8, build sans LTO, mesuré à la création) : ~9 ms par conversation, ~0,56 ms par appareil.

## Expériences d'optimisation (vitesse ou taille du module Wasm)

`matrix-crypto-wasm` expose deux réglages : `-Dwasm.opt.level=s|3` (niveau rustc ; `s` = taille, `3` = vitesse) et
`-Dwasm.opt.flags=-Oz|-O3|none` (options de `wasm-opt`, paquet `binaryen`, utilisé s'il est installé ; `none` l'ignore).
`quarkus-olm/experiment.sh` compare plusieurs réglages bout en bout (wasm, natif, mesures JVM et natif) :
```bash
# si "apt install binaryen" échoue : binaire officiel (testé : version_132), sans droits root
curl -L -o /tmp/binaryen.tgz https://github.com/WebAssembly/binaryen/releases/download/version_132/binaryen-version_132-x86_64-linux.tar.gz
mkdir -p ~/.local/bin && tar -xzf /tmp/binaryen.tgz -C /tmp binaryen-version_132/bin/wasm-opt \
  && cp /tmp/binaryen-version_132/bin/wasm-opt ~/.local/bin/ && wasm-opt --version
quarkus-olm/experiment.sh                    # défaut : "s none", "s -Oz", "3 none", "3 -O3"
quarkus-olm/experiment.sh "3 none" "3 -O3"   # réglages personnalisés
```

### Piège rencontré : classes générées périmées
`quarkus-chicory` 0.0.1 écrit ses classes dans `target/classes` sans supprimer celles d'un build précédent, puis les embarque
toutes. Quand on change de module Wasm sans `clean`, des classes périmées (par exemple `OlmModuleMachineDispatch_4096`) font échouer
`native-image` (« Discovered unresolved method … OlmModuleMachineFuncGroup_0.call_4968 »). Toujours faire `clean` quand le `.wasm` change.

## Piste JVM : `-XX:-DontCompileHugeMethods`
Par défaut, HotSpot ne compile pas (JIT) les méthodes de plus de 8 000 octets de bytecode. Les fonctions Wasm compilées en Java peuvent
dépasser cette taille et rester interprétées par la JVM. Premier essai (module « 3 -O3 », une mesure) : partage de clé vers 50 appareils
115,8 ms -> 71,1 ms avec le drapeau, mémoire +16 %. À confirmer sur le réglage retenu : `quarkus-olm/jvm-experiment.sh` (JVM seule, 3 mesures par cas,
médianes affichées à la fin). Ce drapeau ne se règle qu'au lancement de la JVM : à documenter pour les utilisateurs de la lib.

## Réglages retenus pour la JVM pure (médianes de 3 mesures, 50 appareils)
| réglage | drapeau | machine | conversation | partage de clé |
|---|---|---|---|---|
| `s` sans wasm-opt | défaut | 13,3 | 31,9 | 96,8 |
| `s` sans wasm-opt | `-XX:-DontCompileHugeMethods` | 12,9 | 22,8 | 85,6 |
| `s` + `-Oz` | défaut | 10,2 | 28,7 | 100,8 |
| `s` + `-Oz` | `-XX:-DontCompileHugeMethods` | 11,1 | 27,9 | 94,9 |
| `3` sans wasm-opt | défaut | 14,3 | 33,0 | 115,6 |
| `3` sans wasm-opt | `-XX:-DontCompileHugeMethods` | 14,7 | 23,9 | 85,5 |

Retenu : `opt-level=s` + `wasm-opt -Oz` (module le plus petit, sans effet notable du drapeau JVM). Le drapeau n'aide nettement que les modules
très inlinés (`opt-level=3`). Pour un jar de release : `-Dwasm.opt.required=true` (échec si wasm-opt est absent, build reproductible).

## Vérifier l'arborescence après avoir écrasé les fichiers avec un nouveau zip
Décompresser un zip par-dessus un répertoire existant n'efface pas les fichiers devenus inutiles. `tools/check-tree.sh` compare le répertoire au
`MANIFEST.txt` du zip (SHA-256 de chaque fichier) et affiche : `MODIFIÉ`, `MANQUANT`, `EN PLUS` (reliquats ou fichiers à vous). Il ignore `target/`, `.git`, `.mvn`,
`mvnw*`, les `.wasm` générés et `quarkus-olm/experiments-results/`. `tree` n'affiche pas les fichiers cachés : utiliser `tree -a -I target` pour les voir.

## Modules d'implémentation du chiffrement (étape 2)
`api-additions/` (sources à copier dans vos modules API), `matrix-crypto-wasm-host/` (hôte Java commun et sources Rust), `matrix-crypto-wasm-jvm/` (variante JVM) et le `pom.xml` racine
qui les agrège. Détails, branchement et état de vérification : `notes/etape2-integration.md`.
