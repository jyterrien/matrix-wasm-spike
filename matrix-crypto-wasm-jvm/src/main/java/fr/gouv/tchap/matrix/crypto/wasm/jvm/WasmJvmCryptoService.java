package fr.gouv.tchap.matrix.crypto.wasm.jvm;

import fr.gouv.tchap.matrix.crypto.wasm.ChicoryInvoker;
import fr.gouv.tchap.matrix.crypto.wasm.WasmCryptoService;

/**
 * Chiffrement de bout en bout par un module Wasm optimisé pour la JVM : le Wasm est compilé en classes Java au build
 * ({@code CryptoWasmModule}, généré par {@code chicory-compiler-maven-plugin}), sans compilation à l'exécution.
 *
 * <p>
 * Déclaré dans {@code META-INF/services/fr.gouv.tchap.matrix.crypto.CryptoService} : trouvé automatiquement sur le
 * classpath. Constructeur sans argument : l'instance se crée sans connaître la session.
 */
public final class WasmJvmCryptoService extends WasmCryptoService {

	public static final String NAME = "wasm-jvm";

	public WasmJvmCryptoService() {
		super(NAME, () -> new ChicoryInvoker(CryptoWasmModule.load(), CryptoWasmModule::create));
	}
}
