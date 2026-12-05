# Architecture des modules crypto (proposition, à valider) : révision 2

Principe (décidé) : `matrix-client-api` et `matrix-transport-api` fournissent l'API ; des jars distincts fournissent des
implémentations, qui peuvent dépendre de l'API. L'API n'est pas figée : elle peut évoluer.

Principe de cohérence (décidé) : un seul schéma pour tout ce que l'application peut fournir ou laisser fournir par la lib
(instance Vert.x, magasins `CredentialStore` / `SyncTokenStore`, et maintenant la crypto).

## Le schéma commun
| | Instance Vert.x (transport) | Magasins (`CredentialStore`, `SyncTokenStore`) | Crypto (proposé) |
|---|---|---|---|
| Le développeur fournit | son instance Vert.x | son bean (remplace celui de l'extension) | son instance `CryptoService` (injectée, ou bean CDI qui remplace) |
| Sinon, par défaut | la lib en crée une | `memory` / `file` selon la config | l'implémentation trouvée sur le classpath (jar `matrix-crypto-*`) ; aucune = crypto indisponible |
| Cycle de vie | celui qui crée ferme | idem | idem : le client appelle `start` mais ne ferme jamais une instance injectée |
| Config Quarkus | | `auth.store`, `sync.store`, `*.store-path` | `crypto.enabled` (maître), `crypto.store`, `crypto.store-path`, `crypto.store-key`, `crypto.provider` (si plusieurs) |

Seule différence réelle : la lib n'embarque aucune crypto par défaut (dépendance lourde et optionnelle). Activer la crypto sans
implémentation sur le classpath doit échouer au démarrage avec un message explicite.

## Modules
```
matrix-transport-api               existant   + MatrixRequestExecutor
matrix-client-api                  existant   + CryptoService, CryptoContext, CryptoStateStore ; MatrixEvent évolue
matrix-crypto-wasm-host            nouveau    hôte Java commun + sources du crate Rust
matrix-crypto-wasm-jvm             nouveau    build Wasm opt-level=s + wasm-opt -Oz, classes Chicory précompilées
matrix-crypto-wasm-native          à valider  build Wasm opt-level=3, précompilation, configuration native-image
matrix-crypto-rust-binding-<arch>  existant   binding FFI (libmatrix_sdk_crypto_ffi), un artefact par architecture
```

## API (esquisse, révision 2) : plus de fabrique, le contexte arrive au démarrage
```java
// matrix-transport-api
public interface MatrixRequestExecutor {
	/** Appelle le homeserver avec le jeton courant (renouvellement et rejeu compris, comme TokenProvider). */
	CompletionStage<String> request(String method, String path, String jsonBody);
}

// matrix-client-api, package fr.gouv.tchap.matrix.crypto
/** Instance créable sans connaître la session : le contexte (deviceId...) n'existe qu'après authentification. */
public interface CryptoService extends AutoCloseable {
	String name();
	default boolean isAvailable() { return true; }   // ex. bibliothèque native absente de cette architecture
	CompletionStage<Void> start(CryptoContext context);
	CompletionStage<Void> onSync(String syncResponseJson);
	CompletionStage<String> encrypt(String roomId, String eventType, String contentJson);
	CompletionStage<MatrixEvent> decrypt(MatrixEvent encrypted);
}
public record CryptoContext(String userId, String deviceId, MatrixRequestExecutor requests, CryptoStateStore store, byte[] storeKey) {}
public interface CryptoStateStore {                  // synchrone : appelé depuis le thread crypto
	Optional<byte[]> get(String key);
	void put(String key, byte[] value);
	void delete(String key);
	List<String> keys(String prefix);
}
```
- Une implémentation = une classe à constructeur sans argument déclarée dans `META-INF/services/...CryptoService`.
- Découverte par défaut : helper Quarkus-free dans `matrix-client-core` (`ServiceLoader`, filtré par `isAvailable()`) ; dans l'extension, de préférence à
  la construction (build step) plutôt qu'à l'exécution, pour rester compatible natif (à vérifier).
- `MatrixEvent` : ajouter l'état de déchiffrement (événement chiffré, erreur), en gardant les constructeurs actuels.

## Configuration Quarkus (miroir de `auth.*` et `sync.*`)
```
quarkus.tchap.crypto.enabled     = false          # maître (existant)
quarkus.tchap.crypto.store       = memory | file  # comme auth.store / sync.store ; un bean CryptoStateStore remplace
quarkus.tchap.crypto.store-path  = .tchap/crypto
quarkus.tchap.crypto.store-key   = <secret>       # clé de chiffrement des secrets au repos : variable d'environnement ou secret, comme auth.password
quarkus.tchap.crypto.provider    = <nom>          # seulement s'il y a plusieurs implémentations sur le classpath
```
Règles de démarrage (échec explicite) :
- `crypto.enabled=true` sans implémentation disponible.
- `crypto.enabled=true` avec `auth.mode=token` et `crypto.store=memory` : le token est lié à un appareil fixe dont le serveur connaît déjà les clés ;
  un store en mémoire en recréerait de nouvelles à chaque démarrage. Il faut le store fichier (étape 3).
- `crypto.store=file` avec `auth.store=memory` en mode `password` : l'identité de l'appareil ne survivrait pas (un nouvel appareil à chaque démarrage).

## Store persistant : ce qu'on sait
Le trait `CryptoStore` de `matrix-sdk-crypto` 0.19 compte environ 45 méthodes ; l'implémentation de référence en mémoire fait 1 698 lignes. Piste : déléguer les lectures
à `MemoryStore` et écrire au fil de l'eau vers `CryptoStateStore` (puis rejouer au démarrage), plutôt que tout réimplémenter. À valider par un essai.

## Ordre de travail convenu
1. Valider l'API ci-dessus.
2. `matrix-crypto-wasm-host` + `-jvm` : démarrage, `onSync`, `encrypt`, `decrypt` avec store en mémoire, testés de bout en bout entre deux machines.
3. Store persistant (`CryptoStateStore`).
4. Variante `-native` (valider le compilateur Chicory sans Quarkus en native-image).
5. Variante binding FFI derrière le même `CryptoService`.

## Point de pause convenu : après l'étape 2
On s'interrompt après l'étape 2 pour basculer sur le projet d'implémentation : `matrix-client-core`, `matrix-transport-http` et l'extension Quarkus,
validés en réel sur le bot `quarkus-tchap-bot`. Si tout est correct, on revient ici pour les étapes 3 à 5.

Points d'accroche dans `matrix-client-core` :
1. Après chaque réponse `/sync` : `CryptoService.onSync(json)`, avant de distribuer les événements aux handlers.
2. Pour chaque événement `m.room.encrypted` reçu : `CryptoService.decrypt(event)`, puis distribution de l'événement déchiffré.
3. Pour tout envoi dans un salon chiffré (`Room.encrypted`) : `CryptoService.encrypt(roomId, type, content)`, puis envoi de l'événement chiffré.
4. Un `MatrixRequestExecutor` (jeton courant, renouvellement et rejeu) fourni dans le `CryptoContext`.

Validation sur le bot avec le store en mémoire (étape 3 pas faite) : utiliser `auth.mode=password` avec `auth.store=memory` (nouvel appareil à chaque démarrage,
`logout-on-shutdown` actif par défaut) ; le mode `token` n'est pas valable avant l'étape 3. Un message reçu avant un redémarrage ne sera plus déchiffrable après.

## État (mise à jour) : étape 2 livrée
Voir `notes/etape2-integration.md` : sources de l'API (`api-additions/`), hôte commun, variante JVM, instructions de branchement et de validation.
Écarts avec l'esquisse ci-dessus : `CryptoService.decrypt` rend un `DecryptionResult` (état, type et contenu clairs) et non un `MatrixEvent`, car le core reconstruit
l'événement avec son propre traitement des relations ; `CryptoException` rejoint la famille `MatrixException`. Reste à faire : variante `-native`, store persistant, variante binding FFI.
