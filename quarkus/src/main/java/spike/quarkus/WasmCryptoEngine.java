package spike.quarkus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import com.dylibso.chicory.runtime.ExportFunction;
import com.dylibso.chicory.runtime.Instance;
import com.dylibso.chicory.runtime.Memory;
import com.dylibso.chicory.runtime.Store;
import com.dylibso.chicory.wasi.WasiOptions;
import com.dylibso.chicory.wasi.WasiPreview1;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.quarkiverse.chicory.runtime.wasm.WasmQuarkusContext;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;

/**
 * Hôte du module Wasm de crypto (même ABI que le spike JVM : alloc / dealloc / invoke).
 * La {@link WasmQuarkusContext} fournit la MachineFactory adaptée à l'environnement :
 * compilateur à l'exécution en dev/test, bytecode généré au build en prod, et en natif.
 */
@ApplicationScoped
public class WasmCryptoEngine {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject
    @Named("crypto")
    WasmQuarkusContext context;

    private WasiPreview1 wasi;
    private Instance instance;
    private ExportFunction alloc;
    private ExportFunction dealloc;
    private ExportFunction invoke;
    private Memory memory;
    private long initMillis;

    @PostConstruct
    void init() throws IOException {
        long t0 = System.nanoTime();
        wasi = WasiPreview1.builder().withOptions(WasiOptions.builder().build()).build();
        Store store = new Store().addFunction(wasi.toHostFunctions());
        instance = Instance.builder(context.getWasmModule())
                .withMachineFactory(context.getMachineFactory())
                .withImportValues(store.toImportValues())
                .build();

        // Module "reactor" : _initialize avant tout autre export (s'il est exporté).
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
        initMillis = (System.nanoTime() - t0) / 1_000_000;
    }

    @PreDestroy
    void close() {
        if (wasi != null) {
            wasi.close();
        }
    }

    /** Durée d'instanciation du module (chargement des classes générées comprises). */
    public long initMillis() {
        return initMillis;
    }

    /** Appelle {@code invoke(op, req)} ; renvoie le champ {@code data} ou lève une exception. */
    public synchronized JsonNode call(String op, String requestJson) {
        byte[] opBytes = op.getBytes(StandardCharsets.UTF_8);
        byte[] reqBytes = requestJson.getBytes(StandardCharsets.UTF_8);

        int opPtr = (int) alloc.apply(opBytes.length)[0];
        int reqPtr = (int) alloc.apply(reqBytes.length)[0];
        byte[] out;
        try {
            memory.write(opPtr, opBytes);
            memory.write(reqPtr, reqBytes);
            long packed = invoke.apply(opPtr, opBytes.length, reqPtr, reqBytes.length)[0];
            int outPtr = (int) (packed >>> 32);
            int outLen = (int) (packed & 0xFFFFFFFFL);
            out = memory.readBytes(outPtr, outLen);
            dealloc.apply(outPtr, outLen);
        } finally {
            dealloc.apply(opPtr, opBytes.length);
            dealloc.apply(reqPtr, reqBytes.length);
        }

        JsonNode envelope;
        try {
            envelope = JSON.readTree(out);
        } catch (IOException e) {
            throw new IllegalStateException("réponse du module illisible", e);
        }
        if (!envelope.path("ok").asBoolean(false)) {
            throw new IllegalArgumentException(envelope.path("error").asText("erreur inconnue"));
        }
        return envelope.get("data");
    }

    // ---- helpers Megolm (palier 1) -------------------------------------------------

    public int newOutbound(String[] sessionKeyOut) {
        JsonNode d = call("megolm_outbound_new", "{}");
        sessionKeyOut[0] = d.get("session_key").asText();
        return d.get("handle").asInt();
    }

    public int newInbound(String sessionKey) {
        JsonNode d = call("megolm_inbound_new", JSON.createObjectNode().put("session_key", sessionKey).toString());
        return d.get("handle").asInt();
    }

    public String encrypt(int handle, String plaintext) {
        String req = JSON.createObjectNode().put("handle", handle).put("plaintext", plaintext).toString();
        return call("megolm_outbound_encrypt", req).get("message").asText();
    }

    public String decrypt(int handle, String message) {
        String req = JSON.createObjectNode().put("handle", handle).put("message", message).toString();
        return call("megolm_inbound_decrypt", req).get("plaintext").asText();
    }

    public void release(int handle) {
        call("release", JSON.createObjectNode().put("handle", handle).toString());
    }
}
