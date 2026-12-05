package fr.gouv.tchap.matrix.transport;

import java.util.concurrent.CompletionStage;

/**
 * Appel authentifié du homeserver, fourni par le core à ceux qui ont besoin d'émettre leurs propres requêtes (ex.
 * l'implémentation du chiffrement de bout en bout) sans connaître les jetons.
 *
 * <p>
 * L'implémentation utilise le jeton d'accès courant ({@code TokenProvider#accessToken}), le renouvelle et rejoue la
 * requête une fois quand le serveur le refuse, comme le reste du client. Elle ne ferme jamais le transport.
 * <p>
 * Contrat d'erreur identique à {@link HttpTransport} : en cas d'échec, le {@code CompletionStage} se termine
 * exceptionnellement avec une {@code MatrixException} ({@code MatrixTransportException}, {@code MatrixServerException},
 * {@code RateLimitException}).
 */
public interface MatrixRequestExecutor {

	/**
	 * @param method
	 *            {@code GET}, {@code POST} ou {@code PUT}
	 * @param path
	 *            chemin absolu depuis la racine du homeserver, avec sa query string éventuelle, déjà encodés (ex.
	 *            {@code /_matrix/client/v3/keys/query})
	 * @param jsonBody
	 *            corps JSON, ou {@code null} sans corps (typiquement un {@code GET})
	 * @return le corps de la réponse, lu comme du texte UTF-8
	 */
	CompletionStage<String> request(String method, String path, String jsonBody);
}
