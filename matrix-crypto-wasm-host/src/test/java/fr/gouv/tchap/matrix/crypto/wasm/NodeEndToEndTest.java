package fr.gouv.tchap.matrix.crypto.wasm;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;

/**
 * Exécute le test de bout en bout contre un module Wasm via Node.js. Ignoré sans la propriété {@code tchap.wasm.node}
 * (chemin d'un {@code .wasm}) ou sans {@code node} : c'est un outil de vérification, pas la variante de production.
 */
public class NodeEndToEndTest extends AbstractCryptoEndToEndTest {

	@BeforeAll
	static void requirements() {
		String path = System.getProperty("tchap.wasm.node");
		Assumptions.assumeTrue(path != null && Files.isRegularFile(Path.of(path)), "propriété tchap.wasm.node absente");
	}

	@Override
	protected Supplier<WasmInvoker> invokerFactory() {
		Path wasm = Path.of(System.getProperty("tchap.wasm.node"));
		return () -> {
			try {
				return new NodeWasmInvoker(wasm);
			} catch (UncheckedIOException e) {
				throw e;
			}
		};
	}
}
