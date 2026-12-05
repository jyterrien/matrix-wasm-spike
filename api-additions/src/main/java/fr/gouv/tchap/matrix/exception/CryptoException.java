package fr.gouv.tchap.matrix.exception;

/**
 * Erreur de l'implémentation du chiffrement de bout en bout (module non démarré, requête invalide, échec interne). Les
 * erreurs réseau et serveur restent des {@link MatrixTransportException} / {@link MatrixServerException} : elles
 * traversent l'implémentation telles quelles.
 */
public class CryptoException extends MatrixException {

	private final String code;

	/**
	 * @param code
	 *            code stable de l'erreur (ex. {@code not_started}, {@code invalid_request}, {@code broken})
	 */
	public CryptoException(String code, String message) {
		super(message);
		this.code = code;
	}

	public CryptoException(String code, String message, Throwable cause) {
		super(message, cause);
		this.code = code;
	}

	public String code() {
		return code;
	}
}
