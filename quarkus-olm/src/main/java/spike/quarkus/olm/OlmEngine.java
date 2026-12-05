package spike.quarkus.olm;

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

/** Hôte du module Wasm OlmMachine (ABI alloc / dealloc / invoke), fourni par quarkus-chicory. */
@ApplicationScoped
public class OlmEngine {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject
    @Named("olm")
    WasmQuarkusContext context;

    private WasiPreview1 wasi;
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
        Instance instance = Instance.builder(context.getWasmModule())
                .withMachineFactory(context.getMachineFactory())
                .withImportValues(store.toImportValues())
                .build();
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

    public void machineNew(String userId, String deviceId) {
        String req = JSON.createObjectNode().put("user_id", userId).put("device_id", deviceId).toString();
        call("machine_new", req);
    }

    public JsonNode identityKeys() {
        return call("identity_keys", "{}");
    }

    public int outgoingRequestCount() {
        return call("outgoing_requests", "{}").get("count").asInt();
    }
    public void sessionBench(int rounds, int messages) {
        call("olm_session_bench", JSON.createObjectNode().put("rounds", rounds).put("messages", messages).toString());
    }

    public void fanoutPrepare(int devices) {
        call("olm_fanout_prepare", JSON.createObjectNode().put("devices", devices).toString());
    }

    public int fanoutRun() {
        return call("olm_fanout_run", "{}").get("sessions").asInt();
    }
}
