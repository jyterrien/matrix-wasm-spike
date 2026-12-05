# TODO : spike Wasm → JVM (crypto Matrix)

## Prochaines étapes
- [ ] Relancer `quarkus-olm/experiment.sh "s -Oz" "3 none" "3 -O3"` (avec `clean`, résultats dans `quarkus-olm/experiments-results/`) : le premier essai a
      échoué en natif sur des classes périmées (voir README), seul « s none » a été mesuré.
- [ ] Si le natif échoue encore avec un module optimisé : lire la liste des classes `OlmModule*` après un `clean` et le log « Adding .class file ».
- [ ] Surveiller « Warning: using interpreted mode for WASM function index: N » (fonction trop grosse pour le bytecode, donc lente) : vu avec « 3 -O3 ».
- [ ] Bench en régime établi côté JVM (`/olm/fanout?devices=50&runs=100&warmup=50`, plusieurs fois) : les valeurs varient jusqu'à 35 % d'une exécution à l'autre.
- [ ] Mesure de référence côté FFI : chronométrer 50 créations d'`OlmMachine` dans `libmatrix_sdk_crypto_ffi` (store SQLite, donc pas tout à fait le même travail).
- [ ] **Store persistant** : implémenter le trait `CryptoStore` avec des host functions Java (clé/valeur vers fichier ou base), pour que l'identité de l'appareil survive à un redémarrage.
- [ ] Opérations de flux via `OlmMachine` : `receive_sync_changes`, `mark_request_as_sent`, `share_room_key`, `encrypt`, `decrypt`, sérialisation complète des requêtes sortantes.
- [ ] SPI Java `CryptoEngine` (synchrone, façade `CompletableFuture`) avec deux implémentations : FFI (Panama) et Wasm (Chicory).
- [ ] Java 25 : ajouter `--add-opens java.base/java.lang=ALL-UNNAMED` (surefire et JVM) pour supprimer l'erreur `org.jboss.threads` au shutdown des tests.
- [ ] Installer `wabt` pour activer le garde-fou « imports WASI uniquement » du pom (sinon c'est l'instanciation Chicory qui le vérifie).
- [ ] Surveillance : à chaque changement de tag `matrix-sdk-crypto`, vérifier que la feature `js` de `matrix-sdk-common` (configuration non officielle) passe encore et que les imports restent WASI-only.
- [ ] Mettre à jour le Claude Doc et la feuille `olm-natif-mesures.xlsx` avec les dernières mesures (conversations, partage de clé, build natif 78,6 Mo).

- [x] Réglages JVM pur tranchés : `opt-level=s` + `wasm-opt -Oz` (médianes de 3 mesures ; `-XX:-DontCompileHugeMethods` sans effet notable sur ce module, utile surtout avec `opt-level=3`).
- [ ] Jar : précompilation avec `chicory-compiler-maven-plugin` (goal `compile`, `interpreterFallback` par défaut `FAIL`), module autonome, API transport de la lib tchap à intégrer.

- [ ] **Architecture modulaire** : valider `notes/architecture-modules-crypto.md` (révision 2 : schéma commun avec Vert.x et les magasins, `CryptoService.start(context)`, config `crypto.*`), puis étape 2 : `matrix-crypto-wasm-host` + `-jvm`.
- [x] Étape 2 livrée (hôte + variante JVM + API) : voir `notes/etape2-integration.md`. `./mvnw verify` à la racine : OK chez vous (2 décembre), 4 tests dont le bout en bout dans Chicory.
- [ ] **PAUSE après l'étape 2** : intégrer dans `matrix-client-core` / `matrix-transport-http` / extension Quarkus et valider sur `quarkus-tchap-bot` (voir la note), PUIS reprendre ici : store persistant, variante `-native`, variante binding FFI.

- [ ] Étape 2 : mesurer le module de 3,6 Mo (précompilation, taille du jar, démarrage, débit) ; tester `-Dwasm.lto=true`.
- [ ] Étape 2 : surveiller, à chaque changement de tag, que le patch de `matrix-sdk-common` (spawn paresseux, timeout, sleep sous WASI) s'applique encore.

- [ ] Mesurer avec `-Dtchap.bench=true` (avec et sans `-DargLine="-XX:-DontCompileHugeMethods"`) ; deux fonctions (12 et 1070) retombent sur l'interpréteur de Chicory : vérifier qu'elles ne sont pas sur un chemin chaud.
- [ ] Déplacer `MatrixRequestExecutor` hors du package `fr.gouv.tchap.matrix.transport` (partagé entre deux jars).
- [ ] Brancher dans `matrix-client-core` et l'extension Quarkus (accroches : voir `notes/etape2-integration.md`), puis valider sur `quarkus-tchap-bot`.

## Dans un coin : à évaluer plus tard
- [ ] **Évaluer la réponse « GraalWasm en natif / Chicory AOT » donnée dans une autre discussion**
      → texte intégral et grille d'évaluation : `notes/evaluer-reponse-graalwasm.md`.
