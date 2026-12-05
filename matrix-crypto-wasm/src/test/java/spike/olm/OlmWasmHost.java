package spike.olm;

import com.dylibso.chicory.compiler.MachineFactoryCompiler;
import com.dylibso.chicory.runtime.ExportFunction;
import com.dylibso.chicory.runtime.ImportValues;
import com.dylibso.chicory.runtime.Instance;
import com.dylibso.chicory.runtime.Memory;
import com.dylibso.chicory.wasi.WasiOptions;
import com.dylibso.chicory.wasi.WasiPreview1;
import com.dylibso.chicory.wasm.Parser;
import com.dylibso.chicory.wasm.WasmModule;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Hôte Chicory minimal du module crypto_wasm_jvm.wasm (même ABI que le spike : alloc/dealloc/invoke). */
final class OlmWasmHost implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final WasiPreview1 wasi;
    private final ExportFunction alloc;
    private final ExportFunction dealloc;
    private final ExportFunction invoke;
    private final Memory memory;

    OlmWasmHost(boolean aot) throws IOException {
        byte[] bytes;
        try (InputStream in = OlmWasmHost.class.getResourceAsStream("/wasm/crypto_wasm_jvm.wasm")) {
            if (in == null) {
                throw new IllegalStateException("/wasm/crypto_wasm_jvm.wasm absent du classpath : la build Rust a-t-elle tourné ?");
            }
            bytes = in.readAllBytes();
        }
        WasmModule module = Parser.parse(bytes);
        wasi = WasiPreview1.builder().withOptions(WasiOptions.builder().build()).build();
        ImportValues imports = ImportValues.builder().addFunction(wasi.toHostFunctions()).build();
        Instance.Builder b = Instance.builder(module).withImportValues(imports);
        if (aot) {
            b.withMachineFactory(MachineFactoryCompiler.compile(module));
        }
        Instance instance = b.build();
        try {
            instance.export("_initialize").apply();
        } catch (RuntimeException e) {
            if (!String.valueOf(e.getMessage()).contains("Unknown export")) {
                throw e;
            }
        }
        alloc = instance.export("alloc");
        dealloc = instance.export("dealloc");
        invoke = instance.export("invoke");
        memory = instance.memory();
    }

    synchronized JsonNode call(String op, String requestJson) {
        byte[] o = op.getBytes(StandardCharsets.UTF_8);
        byte[] r = requestJson.getBytes(StandardCharsets.UTF_8);
        int po = (int) alloc.apply(o.length)[0];
        int pr = (int) alloc.apply(r.length)[0];
        byte[] out;
        try {
            memory.write(po, o);
            memory.write(pr, r);
            long packed = invoke.apply(po, o.length, pr, r.length)[0];
            int ptr = (int) (packed >>> 32);
            int len = (int) (packed & 0xFFFFFFFFL);
            out = memory.readBytes(ptr, len);
            dealloc.apply(ptr, len);
        } finally {
            dealloc.apply(po, o.length);
            dealloc.apply(pr, r.length);
        }
        JsonNode env;
        try {
            env = JSON.readTree(out);
        } catch (IOException e) {
            throw new IllegalStateException("réponse illisible", e);
        }
        if (!env.path("ok").asBoolean(false)) {
            throw new IllegalArgumentException(env.path("error").asText("erreur"));
        }
        return env.get("data");
    }

    @Override
    public void close() {
        wasi.close();
    }
}
