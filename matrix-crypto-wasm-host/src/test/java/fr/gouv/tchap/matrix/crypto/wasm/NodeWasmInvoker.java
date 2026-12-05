package fr.gouv.tchap.matrix.crypto.wasm;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;

/**
 * Appel du module Wasm via Node.js (une ligne JSON par appel). Réservé aux tests : permet de vérifier le service Java
 * contre le vrai module dans un environnement où Chicory n'est pas disponible. Les variantes de production utilisent
 * {@link ChicoryInvoker}.
 */
final class NodeWasmInvoker implements WasmInvoker {

	private static final ObjectMapper JSON = new ObjectMapper();

	private final Process process;
	private final BufferedWriter toNode;
	private final BufferedReader fromNode;

	NodeWasmInvoker(Path wasm) {
		try (InputStream script = NodeWasmInvoker.class.getResourceAsStream("/node-bridge.mjs")) {
			Path bridge = Files.createTempFile("node-bridge", ".mjs");
			bridge.toFile().deleteOnExit();
			Files.copy(script, bridge, StandardCopyOption.REPLACE_EXISTING);
			process = new ProcessBuilder("node", "--no-warnings", bridge.toString(), wasm.toString())
					.redirectError(ProcessBuilder.Redirect.INHERIT).start();
			toNode = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
			fromNode = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	@Override
	public synchronized String invoke(String op, String requestJson) {
		try {
			toNode.write(JSON.writeValueAsString(Map.of("op", op, "req", requestJson)));
			toNode.newLine();
			toNode.flush();
			String line = fromNode.readLine();
			if (line == null) {
				throw new IllegalStateException("Le processus Node s'est arrêté (trappe du module Wasm ?)");
			}
			return line;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	@Override
	public void close() {
		process.destroy();
	}
}
