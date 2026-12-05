package fr.gouv.tchap.matrix.crypto.wasm;

/**
 * Appelle le module Wasm de chiffrement : une opération nommée, une requête JSON, une réponse JSON.
 *
 * <p>
 * Le format est celui du module (voir {@code lib.rs}) : la réponse est l'enveloppe
 * {@code {"ok":true,"data":{...}}} ou {@code {"ok":false,"error":"...","code":"..."}}. Une implémentation n'a pas à être
 * thread-safe : {@link WasmCryptoService} ne l'appelle que depuis un seul thread.
 */
public interface WasmInvoker extends AutoCloseable {

	String invoke(String op, String requestJson);

	@Override
	void close();
}
