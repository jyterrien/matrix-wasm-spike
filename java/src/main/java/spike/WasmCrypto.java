package spike;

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
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Hôte JVM du module {@code crypto_wasm_spike.wasm} (cible wasm32-wasip1) via Chicory.
 *
 * <p>ABI du module (voir rust/src/lib.rs) : {@code alloc}, {@code dealloc}, {@code invoke}
 * (dispatch JSON, retour {@code (ptr << 32) | len}) et {@code add} (appel pur).
 *
 * <p>Un {@link Instance} Chicory n'est pas conçu pour des accès concurrents : tous les appels
 * sont sérialisés ({@code synchronized}).
 */
public final class WasmCrypto implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final WasiPreview1 wasi;
    private final Instance instance;
    private final ExportFunction alloc;
    private final ExportFunction dealloc;
    private final ExportFunction invoke;
    private final ExportFunction add;
    private final Memory memory;

    private WasmCrypto(WasiPreview1 wasi, Instance instance) {
        this.wasi = wasi;
        this.instance = instance;
        this.alloc = instance.export("alloc");
        this.dealloc = instance.export("dealloc");
        this.invoke = instance.export("invoke");
        this.add = instance.export("add");
        this.memory = instance.memory();
    }

    /**
     * @param wasmFile chemin du module
     * @param aot      {@code true} : compile le Wasm en bytecode JVM au chargement
     *                 (en production on le fait au build, cf. quarkus-chicory)
     */
    public static WasmCrypto load(Path wasmFile, boolean aot) {
        WasmModule module = Parser.parse(wasmFile);
        // WASI preview 1 : fournit random_get (aléa), clock_time_get, environ_*, fd_write...
        WasiPreview1 wasi = WasiPreview1.builder().withOptions(WasiOptions.builder().build()).build();
        ImportValues imports = ImportValues.builder().addFunction(wasi.toHostFunctions()).build();

        Instance.Builder builder = Instance.builder(module).withImportValues(imports);
        if (aot) {
            builder.withMachineFactory(MachineFactoryCompiler.compile(module));
        }
        Instance instance = builder.build();

        // Module "reactor" : _initialize doit être appelé une fois avant tout autre export.
        if (hasExport(instance, "_initialize")) {
            instance.export("_initialize").apply();
        }
        return new WasmCrypto(wasi, instance);
    }

    private static boolean hasExport(Instance instance, String name) {
        try {
            instance.export(name);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ palier 0

    /** Appel pur d'une fonction Wasm : aucun échange de mémoire. */
    public synchronized int add(int a, int b) {
        return (int) add.apply(a, b)[0];
    }

    public JsonNode ping() {
        return call("ping", "{}");
    }

    public JsonNode version() {
        return call("version", "{}");
    }

    /** Génère une clé Curve25519 : exerce l'aléa WASI ({@code random_get}). */
    public String randomPublicKey() {
        return call("random_key", "{}").get("curve25519_public").asText();
    }

    // ------------------------------------------------------------------ palier 1 : Megolm

    public MegolmOutbound newOutbound() {
        JsonNode d = call("megolm_outbound_new", "{}");
        return new MegolmOutbound(d.get("handle").asInt(), d.get("session_id").asText(),
                d.get("session_key").asText());
    }

    public MegolmInbound newInbound(String sessionKey) {
        ObjectNode req = JSON.createObjectNode().put("session_key", sessionKey);
        JsonNode d = call("megolm_inbound_new", req.toString());
        return new MegolmInbound(d.get("handle").asInt(), d.get("session_id").asText());
    }

    /** Session Megolm sortante (chiffrement). */
    public final class MegolmOutbound implements AutoCloseable {
        private final int handle;
        public final String sessionId;
        public final String sessionKey;

        private MegolmOutbound(int handle, String sessionId, String sessionKey) {
            this.handle = handle;
            this.sessionId = sessionId;
            this.sessionKey = sessionKey;
        }

        /** @return le message chiffré, en base64 */
        public String encrypt(String plaintext) {
            ObjectNode req = JSON.createObjectNode().put("handle", handle).put("plaintext", plaintext);
            return call("megolm_outbound_encrypt", req.toString()).get("message").asText();
        }

        @Override
        public void close() {
            release(handle);
        }
    }

    /** Session Megolm entrante (déchiffrement). */
    public final class MegolmInbound implements AutoCloseable {
        private final int handle;
        public final String sessionId;

        private MegolmInbound(int handle, String sessionId) {
            this.handle = handle;
            this.sessionId = sessionId;
        }

        public String decrypt(String base64Message) {
            ObjectNode req = JSON.createObjectNode().put("handle", handle).put("message", base64Message);
            return call("megolm_inbound_decrypt", req.toString()).get("plaintext").asText();
        }

        @Override
        public void close() {
            release(handle);
        }
    }

    private void release(int handle) {
        call("release", JSON.createObjectNode().put("handle", handle).toString());
    }

    // ------------------------------------------------------------------ marshalling

    /**
     * Appelle {@code invoke(op, req)} : écrit les entrées dans la mémoire de l'invité (via
     * {@code alloc}), lit la réponse JSON, libère tout (via {@code dealloc}).
     *
     * @return le champ {@code data} de la réponse
     * @throws WasmCryptoException si le module répond {@code ok:false}
     */
    public synchronized JsonNode call(String op, String requestJson) {
        byte[] opBytes = op.getBytes(StandardCharsets.UTF_8);
        byte[] reqBytes = requestJson.getBytes(StandardCharsets.UTF_8);

        int opPtr = (int) alloc.apply(opBytes.length)[0];
        int reqPtr = (int) alloc.apply(reqBytes.length)[0];
        long packed;
        byte[] out;
        int outPtr;
        int outLen;
        try {
            memory.write(opPtr, opBytes);
            memory.write(reqPtr, reqBytes);

            packed = invoke.apply(opPtr, opBytes.length, reqPtr, reqBytes.length)[0];
            outPtr = (int) (packed >>> 32);
            outLen = (int) (packed & 0xFFFFFFFFL);
            out = memory.readBytes(outPtr, outLen); // copie : la mémoire peut être réallouée
            dealloc.apply(outPtr, outLen);
        } finally {
            dealloc.apply(opPtr, opBytes.length);
            dealloc.apply(reqPtr, reqBytes.length);
        }

        JsonNode envelope;
        try {
            envelope = JSON.readTree(out);
        } catch (IOException e) {
            throw new WasmCryptoException("réponse du module illisible", e);
        }
        if (!envelope.path("ok").asBoolean(false)) {
            throw new WasmCryptoException(envelope.path("error").asText("erreur inconnue"));
        }
        return envelope.get("data");
    }

    @Override
    public void close() {
        wasi.close();
    }
}
