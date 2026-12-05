# Étape 2 : livré, et comment le brancher dans le bot

## Ce qui est livré
| Dossier | Rôle |
|---|---|
| `api-additions/` | Sources à COPIER dans vos modules API : `MatrixRequestExecutor` (transport), `CryptoService`, `CryptoContext`, `CryptoStateStore`, `DecryptionResult` (`fr.gouv.tchap.matrix.crypto`), `CryptoException` (`fr.gouv.tchap.matrix.exception`) |
| `matrix-crypto-wasm-host/` | Hôte Java commun : `WasmCryptoService` (threads, pompe de requêtes, membres, rotation de clé), `ChicoryInvoker`, test de bout en bout abstrait + faux homeserver ; sources du crate Rust et patch de `matrix-sdk-common` |
| `matrix-crypto-wasm-jvm/` | Variante JVM : Rust -> Wasm (`opt-level=s`, `wasm-opt -Oz`), précompilation par `chicory-compiler-maven-plugin`, `WasmJvmCryptoService` déclaré pour `ServiceLoader` |
| `pom.xml` (racine) | Parent et agrégateur des deux modules |

## Construire
```bash
# 1. copier api-additions/src/main/java/** dans vos modules API (mêmes packages ; si matrix-client-api ne dépend pas de matrix-transport-api, tout dans matrix-client-api), les construire
# 2. adapter <tchap.groupId> et <tchap.matrix.version> dans pom.xml (défauts : fr.gouv.tchap et 0.1.0-SNAPSHOT)
./mvnw verify                    # depuis la racine : hôte puis variante JVM (clone, patch, cargo, précompilation, tests)
./mvnw verify -Dwasm.opt.required=true   # build de release : échec si wasm-opt est absent
```
Prérequis : rustc >= 1.96 + `rustup`, `git` ; `wasm-opt` (binaryen) conseillé ; `wabt` optionnel (contrôle des imports). Mémoire : la précompilation d'un module de 3,6 Mo
est gourmande, prévoir `MAVEN_OPTS=-Xmx4g`.

## Brancher (points d'accroche dans `matrix-client-core`)
```java
// 1. une fois authentifié (session.userId(), session.deviceId()), avant de démarrer la boucle /sync
crypto.start(new CryptoContext(userId, deviceId, requestExecutor, cryptoStore, null));

// 2. pour chaque réponse /sync, AVANT de distribuer ses événements
crypto.onSync(syncResponseJson).thenCompose(v -> dispatch(events));

// 3. pour chaque événement de type m.room.encrypted
crypto.decrypt(event).thenAccept(r -> {
    if (r.isDecrypted())   { /* reconstruire l'événement avec r.eventType() et r.contentJson(), le distribuer */ }
    else if (r.status() == MISSING_KEY) { /* clé pas encore arrivée : réessayer après un prochain /sync */ }
    else                   { /* r.error() : illisible */ }
});

// 4. pour tout envoi dans un salon chiffré (Room.encrypted)
crypto.encrypt(roomId, "m.room.message", contentJson)
      .thenCompose(encrypted -> transport.put(".../rooms/{roomId}/send/m.room.encrypted/{txnId}", token, encrypted));
```
`requestExecutor` : un `MatrixRequestExecutor` du core (jeton courant, renouvellement et rejeu sur refus).
Découverte par défaut : `ServiceLoader.load(CryptoService.class)` (filtrer par `isAvailable()`), ou instance fournie par l'application.

## Conditions de validation sur le bot
- Store crypto EN MÉMOIRE seulement : `auth.mode=password` avec `auth.store=memory` (nouvel appareil à chaque démarrage, `logout-on-shutdown` actif). Pas le mode `token`.
- Un message reçu avant un redémarrage ne sera plus déchiffrable après.
- Appeler `encrypt` seulement après la fin de `start`.

## Ce qui est vérifié, et ce qui ne l'est pas
Vérifié (bac à sable, avec le VRAI module Wasm exécuté par Node et le VRAI code Java de `WasmCryptoService`) : Alice chiffre et Bob déchiffre ; `MISSING_KEY` avant l'arrivée de la clé ;
pas de nouveau partage au message suivant ; mise en cache des membres ; un membre parti ne lit pas les messages suivants (clé de salon renouvelée) ; refus avant `start`.
Non vérifié : les builds Maven des deux modules (Maven Central inaccessible depuis mon environnement) ; l'exécution dans Chicory du module de 3,6 Mo (temps et taille de la précompilation,
fonctions retombant sur l'interpréteur) ; la cible `wasm32-wasip1` non-threads (testé sur la variante threads) ; un vrai homeserver.

## Limites connues (étapes suivantes)
Store en mémoire ; pas de vérification des appareils ni de cross-signing ; pas de sauvegarde de clés ; médias chiffrés non pris en charge ; le module Wasm est passé de 1,3 Mo à 3,6 Mo
(sans LTO ni wasm-opt) avec le flux complet : mesurer le jar, le démarrage et le débit avec `-Dwasm.lto=true`.

## Résultat de la première exécution chez vous (2 décembre)
`./mvnw verify` à la racine : SUCCESS en 26 s. Le module compilé (LTO + `wasm-opt -Oz`) fait 2 477 368 octets. Les 4 tests de la variante JVM passent, dont le test de bout en bout
**dans Chicory avec le module précompilé** (2,7 s pour 3 scénarios) : cela valide la cible `wasm32-wasip1`, le plugin de précompilation et l'exécution Chicory.
Le plugin signale deux fonctions retombées sur l'interpréteur (index 12 et 1070, trop grosses pour le bytecode). Impact inconnu : mesurer avec le test `timingReport`.

## Mesurer : `-Dtchap.bench=true`
```bash
./mvnw verify -pl matrix-crypto-wasm-jvm -Dtchap.bench=true -Dtchap.bench.members=10     # salon de 10 membres, 100 messages
./mvnw verify -pl matrix-crypto-wasm-jvm -Dtchap.bench=true -DargLine="-XX:-DontCompileHugeMethods"   # avec le drapeau JVM
```
Affiche : démarrage d'un service, premier envoi (sessions Olm, réclamation de clés, partage de la clé de salon), envoi suivant, réception de la clé, déchiffrement.
Repère (V8 via Node, pont de test, donc indicatif seulement) : démarrage 244 ms ; premier envoi à 9 appareils 58 ms ; envoi suivant 3,4 ms ; déchiffrement 1,35 ms.
Piste d'optimisation si l'envoi courant est trop cher : chaque envoi refait `update_tracked_users`, la pompe, `get_missing_sessions` et `share_room_key` (au moins 5 appels Wasm) ;
on peut les sauter tant que ni les membres ni les listes d'appareils n'ont changé (non fait : mesurer d'abord).

## Remarque sur les packages
`MatrixRequestExecutor` est dans le package `fr.gouv.tchap.matrix.transport` mais, chez vous, dans le module `matrix-client-api` (qui ne dépend pas de `matrix-transport-api`) : le package est donc
partagé entre deux jars. Sans conséquence sur le classpath, mais à éviter avec JPMS. Recommandation : le déplacer dans un package du client (par ex. `fr.gouv.tchap.matrix.client`).
