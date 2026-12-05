package spike.quarkus.olm;

import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;

import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

@Path("/olm")
@Produces(MediaType.APPLICATION_JSON)
public class OlmResource {

    /** L'état de la machine vit dans le module Wasm (une seule machine à la fois) : on sérialise les séquences. */
    private static final Object LOCK = new Object();

    @Inject
    OlmEngine engine;

    @GET
    @Path("/info")
    public Map<String, Object> info() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("native", "runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode")));
        m.put("java", System.getProperty("java.version"));
        m.put("wasm_init_ms", engine.initMillis());
        return m;
    }

    /** Crée une OlmMachine (store en mémoire) et renvoie ses clés d'identité et le nombre de requêtes sortantes. */
    @GET
    @Path("/machine")
    public Map<String, Object> machine(@QueryParam("user") @DefaultValue("@alice:example.org") String user,
            @QueryParam("device") @DefaultValue("ALICEDEVICE") String device) {
        synchronized (LOCK) {
            long t0 = System.nanoTime();
            try {
                engine.machineNew(user, device);
            } catch (IllegalArgumentException e) {
                throw new WebApplicationException(e.getMessage(), Response.Status.BAD_REQUEST);
            }
            long micros = (System.nanoTime() - t0) / 1_000;
            JsonNode keys = engine.identityKeys();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ed25519", keys.get("ed25519").asText());
            m.put("curve25519", keys.get("curve25519").asText());
            m.put("outgoing_requests", engine.outgoingRequestCount());
            m.put("create_micros", micros);
            return m;
        }
    }

    /** Crée {@code n} machines (après {@code warmup} tours non comptés) : coût de génération des clés + OlmMachine. */
    @GET
    @Path("/bench")
    public Map<String, Object> bench(@QueryParam("n") @DefaultValue("20") int n,
            @QueryParam("warmup") @DefaultValue("5") int warmup) {
        synchronized (LOCK) {
            for (int i = 0; i < warmup; i++) {
                engine.machineNew("@bench:example.org", "W" + i);
            }
            long t0 = System.nanoTime();
            for (int i = 0; i < n; i++) {
                engine.machineNew("@bench:example.org", "D" + i);
            }
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("n", n);
            m.put("warmup", warmup);
            m.put("total_ms", Math.round(ms));
            m.put("ms_per_machine", Math.round(ms / n * 100.0) / 100.0);
            return m;
        }
    }
    /**
     * Coût d'une conversation Olm complète : 2 comptes, session, premier message (PreKey), puis {@code messages}
     * messages en alternance. Niveau vodozemac (hors OlmMachine).
     */
    @GET
    @Path("/conversations")
    public Map<String, Object> conversations(@QueryParam("n") @DefaultValue("20") int n,
            @QueryParam("messages") @DefaultValue("10") int messages,
            @QueryParam("warmup") @DefaultValue("5") int warmup) {
        synchronized (LOCK) {
            engine.sessionBench(warmup, messages);
            long t0 = System.nanoTime();
            engine.sessionBench(n, messages);
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("n", n);
            m.put("messages", messages);
            m.put("total_ms", Math.round(ms));
            m.put("ms_per_conversation", Math.round(ms / n * 100.0) / 100.0);
            return m;
        }
    }

    /**
     * Équivalent d'un partage de clé de salon : pour {@code devices} appareils, une session Olm sortante et un
     * chiffrement. La préparation des destinataires n'est pas chronométrée.
     */
    @GET
    @Path("/fanout")
    public Map<String, Object> fanout(@QueryParam("devices") @DefaultValue("50") int devices,
            @QueryParam("runs") @DefaultValue("20") int runs,
            @QueryParam("warmup") @DefaultValue("5") int warmup) {
        synchronized (LOCK) {
            engine.fanoutPrepare(devices);
            for (int i = 0; i < warmup; i++) {
                engine.fanoutRun();
            }
            long t0 = System.nanoTime();
            for (int i = 0; i < runs; i++) {
                engine.fanoutRun();
            }
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("devices", devices);
            m.put("runs", runs);
            m.put("total_ms", Math.round(ms));
            m.put("ms_per_share", Math.round(ms / runs * 100.0) / 100.0);
            m.put("ms_per_device", Math.round(ms / ((double) runs * devices) * 1000.0) / 1000.0);
            return m;
        }
    }
}
