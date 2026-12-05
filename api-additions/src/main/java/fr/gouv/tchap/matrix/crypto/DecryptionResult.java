package fr.gouv.tchap.matrix.crypto;

import java.util.Objects;

/**
 * Résultat du déchiffrement d'un événement {@code m.room.encrypted}.
 *
 * <p>
 * Le core reconstruit l'événement clair à partir de {@link #eventType()} et {@link #contentJson()} avec son propre
 * traitement des événements (relations de thread, de réponse, d'édition) : ce résultat ne porte donc pas de
 * {@code MatrixEvent}.
 *
 * @param status
 *            issue du déchiffrement
 * @param eventType
 *            type de l'événement clair (ex. {@code m.room.message}), ou {@code null} si non déchiffré
 * @param contentJson
 *            contenu clair en JSON, ou {@code null} si non déchiffré
 * @param error
 *            description de l'échec, ou {@code null} si déchiffré
 * @param senderCurve25519Key
 *            clé Curve25519 de l'appareil expéditeur, ou {@code null}
 * @param claimedEd25519Key
 *            clé Ed25519 que l'expéditeur déclare (non vérifiée sans vérification de l'appareil), ou {@code null}
 */
public record DecryptionResult(Status status, String eventType, String contentJson, String error,
		String senderCurve25519Key, String claimedEd25519Key) {

	public enum Status {
		/** Déchiffré. */
		DECRYPTED,
		/**
		 * Clé de salon inconnue : elle n'est peut-être pas encore arrivée. Réessayer après un prochain {@code /sync}.
		 */
		MISSING_KEY,
		/** Déchiffrement impossible (événement corrompu, session invalide...). Inutile de réessayer. */
		FAILED
	}

	public DecryptionResult {
		Objects.requireNonNull(status, "status is required");
	}

	public static DecryptionResult decrypted(String eventType, String contentJson, String senderCurve25519Key,
			String claimedEd25519Key) {
		return new DecryptionResult(Status.DECRYPTED, eventType, contentJson, null, senderCurve25519Key,
				claimedEd25519Key);
	}

	public static DecryptionResult missingKey(String error) {
		return new DecryptionResult(Status.MISSING_KEY, null, null, error, null, null);
	}

	public static DecryptionResult failed(String error) {
		return new DecryptionResult(Status.FAILED, null, null, error, null, null);
	}

	public boolean isDecrypted() {
		return status == Status.DECRYPTED;
	}
}
