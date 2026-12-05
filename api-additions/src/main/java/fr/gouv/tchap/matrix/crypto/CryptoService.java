package fr.gouv.tchap.matrix.crypto;

import fr.gouv.tchap.matrix.event.MatrixEvent;
import java.util.concurrent.CompletionStage;

/**
 * Chiffrement de bout en bout (Olm / Megolm) pour un appareil. Plusieurs implémentations existent, fournies par des jars
 * distincts ; l'application en fournit une, ou laisse le client prendre celle qu'il trouve sur le classpath.
 *
 * <p>
 * Une instance se crée sans connaître la session : le contexte n'arrive qu'à {@link #start}, une fois authentifié.
 * Comme pour {@code HttpTransport}, celui qui crée l'instance la ferme ; le client appelle {@link #start} mais ne ferme
 * jamais une instance qu'on lui a injectée.
 *
 * <p>
 * Ordre d'utilisation par le client : {@link #start} une fois ; ensuite, pour chaque réponse {@code /sync},
 * {@link #onSync} <em>avant</em> de distribuer les événements, puis {@link #decrypt} pour chaque événement
 * {@code m.room.encrypted} ; {@link #encrypt} pour tout envoi dans un salon chiffré. Les implémentations sérialisent
 * leurs opérations et ne bloquent jamais le thread de l'appelant.
 */
public interface CryptoService extends AutoCloseable {

	/** Nom de l'implémentation (ex. {@code wasm-jvm}), pour la sélectionner ou la journaliser. */
	String name();

	/**
	 * Faux si l'implémentation ne peut pas fonctionner ici (ex. bibliothèque native absente de cette architecture) : le
	 * client l'ignore.
	 */
	default boolean isAvailable() {
		return true;
	}

	/**
	 * Charge ou crée l'identité de l'appareil et publie ses clés sur le homeserver.
	 *
	 * @throws IllegalStateException
	 *             (dans l'étape échouée) si le service est déjà démarré
	 */
	CompletionStage<Void> start(CryptoContext context);

	/**
	 * Traite la partie chiffrement d'une réponse {@code /sync} : événements to-device (clés de salon reçues), listes
	 * d'appareils, compteurs de clés. À appeler avec le JSON brut de la réponse.
	 */
	CompletionStage<Void> onSync(String syncResponseJson);

	/**
	 * Chiffre le contenu d'un événement pour un salon : récupère les membres, établit les sessions manquantes, partage la
	 * clé de salon si besoin.
	 *
	 * @param contentJson
	 *            contenu clair de l'événement (ex. {@code {"msgtype":"m.text","body":"..."}})
	 * @return le contenu à envoyer dans un événement {@code m.room.encrypted}, en JSON
	 */
	CompletionStage<String> encrypt(String roomId, String eventType, String contentJson);

	/**
	 * Déchiffre un événement {@code m.room.encrypted}. N'échoue pas quand la clé manque : voir
	 * {@link DecryptionResult.Status#MISSING_KEY}.
	 */
	CompletionStage<DecryptionResult> decrypt(MatrixEvent encrypted);

	/** Libère les ressources. Idempotent. Sans exception vérifiée. */
	@Override
	void close();
}
