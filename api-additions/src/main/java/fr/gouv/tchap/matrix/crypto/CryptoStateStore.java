package fr.gouv.tchap.matrix.crypto;

import java.util.List;
import java.util.Optional;

/**
 * Persistance de l'état du chiffrement (identité de l'appareil, sessions, clés de salon) sous forme clé/valeur.
 *
 * <p>
 * Contrairement à {@code CredentialStore} et {@code SyncTokenStore}, cette interface est <strong>synchrone</strong> :
 * elle est appelée depuis le thread dédié du chiffrement, jamais depuis un thread Vert.x, et peut donc bloquer. Les
 * clés sont des chaînes opaques ; les valeurs sont opaques et déjà chiffrées par l'implémentation du chiffrement
 * lorsqu'elles contiennent des secrets (voir {@link CryptoContext#storeKey()}).
 */
public interface CryptoStateStore {

	Optional<byte[]> get(String key);

	void put(String key, byte[] value);

	void delete(String key);

	/** Les clés qui commencent par {@code prefix}, dans un ordre quelconque. */
	List<String> keys(String prefix);
}
