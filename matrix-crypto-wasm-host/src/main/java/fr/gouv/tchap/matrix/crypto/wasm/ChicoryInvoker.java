package fr.gouv.tchap.matrix.crypto.wasm;

import com.dylibso.chicory.runtime.ExportFunction;
import com.dylibso.chicory.runtime.ImportValues;
import com.dylibso.chicory.runtime.Instance;
import com.dylibso.chicory.runtime.Machine;
import com.dylibso.chicory.runtime.Memory;
import com.dylibso.chicory.wasi.WasiOptions;
import com.dylibso.chicory.wasi.WasiPreview1;
import com.dylibso.chicory.wasm.WasmModule;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;

/**
 * Hôte Chicory du module Wasm (ABI : {@code alloc}, {@code dealloc}, {@code invoke}). Le module et sa fabrique de machine
 * viennent de la variante (précompilés en bytecode au build).
 */
public final class ChicoryInvoker implements WasmInvoker {

	private final WasiPreview1 wasi;
	private final ExportFunction alloc;
	private final ExportFunction dealloc;
	private final ExportFunction invokeFn;
	private final Memory memory;

	/**
	 * @param module
	 *            module Wasm analysé
	 * @param machineFactory
	 *            fabrique d'exécution (le bytecode précompilé), ou {@code null} pour l'interpréteur (très lent)
	 */
	public ChicoryInvoker(WasmModule module, Function<Instance, Machine> machineFactory) {
		// WASI preview 1 : aléa (random_get), horloge, variables d'environnement. Aucun accès au système de fichiers.
		this.wasi = WasiPreview1.builder().withOptions(WasiOptions.builder().build()).build();
		ImportValues imports = ImportValues.builder().addFunction(wasi.toHostFunctions()).build();
		Instance.Builder builder = Instance.builder(module).withImportValues(imports);
		if (machineFactory != null) {
			builder.withMachineFactory(machineFactory);
		}
		Instance instance = builder.build();

		// Module « reactor » : _initialize avant tout autre export, s'il est exporté.
		try {
			instance.export("_initialize").apply();
		} catch (RuntimeException e) {
			if (!String.valueOf(e.getMessage()).contains("Unknown export")) {
				throw e;
			}
		}
		this.alloc = instance.export("alloc");
		this.dealloc = instance.export("dealloc");
		this.invokeFn = instance.export("invoke");
		this.memory = instance.memory();
	}

	@Override
	public String invoke(String op, String requestJson) {
		byte[] opBytes = op.getBytes(StandardCharsets.UTF_8);
		byte[] reqBytes = requestJson.getBytes(StandardCharsets.UTF_8);
		int opPtr = (int) alloc.apply(opBytes.length)[0];
		int reqPtr = (int) alloc.apply(reqBytes.length)[0];
		byte[] out;
		try {
			memory.write(opPtr, opBytes);
			memory.write(reqPtr, reqBytes);
			long packed = invokeFn.apply(opPtr, opBytes.length, reqPtr, reqBytes.length)[0];
			int outPtr = (int) (packed >>> 32);
			int outLen = (int) (packed & 0xFFFFFFFFL);
			out = memory.readBytes(outPtr, outLen); // copie : la mémoire peut être réallouée
			dealloc.apply(outPtr, outLen);
		} finally {
			dealloc.apply(opPtr, opBytes.length);
			dealloc.apply(reqPtr, reqBytes.length);
		}
		return new String(out, StandardCharsets.UTF_8);
	}

	@Override
	public void close() {
		wasi.close();
	}
}
