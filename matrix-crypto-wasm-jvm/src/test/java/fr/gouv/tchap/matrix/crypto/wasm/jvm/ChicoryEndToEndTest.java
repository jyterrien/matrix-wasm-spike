package fr.gouv.tchap.matrix.crypto.wasm.jvm;

import fr.gouv.tchap.matrix.crypto.wasm.AbstractCryptoEndToEndTest;
import fr.gouv.tchap.matrix.crypto.wasm.ChicoryInvoker;
import fr.gouv.tchap.matrix.crypto.wasm.WasmInvoker;
import java.util.function.Supplier;

/** Test de bout en bout (Alice chiffre, Bob déchiffre, départ d'un membre...) avec le module précompilé de cette variante. */
public class ChicoryEndToEndTest extends AbstractCryptoEndToEndTest {

	@Override
	protected Supplier<WasmInvoker> invokerFactory() {
		return () -> new ChicoryInvoker(CryptoWasmModule.load(), CryptoWasmModule::create);
	}
}
