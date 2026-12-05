package fr.gouv.tchap.matrix.crypto;

import fr.gouv.tchap.matrix.transport.MatrixRequestExecutor;
import java.util.Objects;

/**
 * Ce que le client donne au service de chiffrement une fois authentifié : l'identité de l'appareil et les moyens de parler
 * au homeserver et de persister.
 *
 * @param userId
 *            identifiant du compte, tel que le serveur le renvoie (ex. {@code @bot:example.com})
 * @param deviceId
 *            identifiant de l'appareil ; l'identité cryptographique lui est liée
 * @param requests
 *            appels authentifiés du homeserver (jeton, renouvellement et rejeu inclus)
 * @param store
 *            persistance de l'état du chiffrement
 * @param storeKey
 *            clé de chiffrement des secrets au repos (32 octets), fournie par l'application et jamais stockée avec les
 *            données ; {@code null} tant que le store n'est pas persistant
 */
public record CryptoContext(String userId, String deviceId, MatrixRequestExecutor requests, CryptoStateStore store,
		byte[] storeKey) {

	public CryptoContext {
		Objects.requireNonNull(userId, "userId is required");
		Objects.requireNonNull(deviceId, "deviceId is required");
		Objects.requireNonNull(requests, "requests is required");
		Objects.requireNonNull(store, "store is required");
		storeKey = storeKey == null ? null : storeKey.clone();
	}

	/** Copie défensive. */
	@Override
	public byte[] storeKey() {
		return storeKey == null ? null : storeKey.clone();
	}

	/** Ne montre jamais la clé : cette valeur finit facilement dans un journal. */
	@Override
	public String toString() {
		return "CryptoContext[userId=" + userId + ", deviceId=" + deviceId + ", storeKey="
				+ (storeKey == null ? "none" : "***") + "]";
	}
}
