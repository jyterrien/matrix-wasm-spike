package spike.quarkus;

import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;

@Path("/crypto")
@Produces(MediaType.APPLICATION_JSON)
public class CryptoResource {

    @Inject
    WasmCryptoEngine engine;

    @GET
    @Path("/info")
    public Map<String, Object> info() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("native", "runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode")));
        m.put("java", System.getProperty("java.version"));
        m.put("wasm_init_ms", engine.initMillis());
        return m;
    }

    @GET
    @Path("/ping")
    public Map<String, Object> ping() {
        return Map.of("pong", engine.call("ping", "{}").get("pong").asBoolean());
    }

    @GET
    @Path("/roundtrip")
    public Map<String, Object> roundtrip(@QueryParam("text") @DefaultValue("Bonjour Tchap") String text) {
        String[] key = new String[1];
        int out = engine.newOutbound(key);
        int in = engine.newInbound(key[0]);
        try {
            String cipher = engine.encrypt(out, text);
            String plain = engine.decrypt(in, cipher);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("cipher_length", cipher.length());
            m.put("plaintext", plain);
            m.put("match", text.equals(plain));
            return m;
        } finally {
            engine.release(out);
            engine.release(in);
        }
    }

    /** n aller-retours (chiffrer + déchiffrer) de {@code size} caractères, après {@code warmup} tours non comptés. */
    @GET
    @Path("/bench")
    public Map<String, Object> bench(@QueryParam("n") @DefaultValue("100") int n,
            @QueryParam("size") @DefaultValue("2000") int size,
            @QueryParam("warmup") @DefaultValue("50") int warmup) {
        String payload = "x".repeat(size);
        String[] key = new String[1];
        int out = engine.newOutbound(key);
        int in = engine.newInbound(key[0]);
        try {
            for (int i = 0; i < warmup; i++) {
                engine.decrypt(in, engine.encrypt(out, payload));
            }
            long t0 = System.nanoTime();
            for (int i = 0; i < n; i++) {
                engine.decrypt(in, engine.encrypt(out, payload));
            }
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("n", n);
            m.put("size", size);
            m.put("warmup", warmup);
            m.put("total_ms", Math.round(ms));
            m.put("ms_per_roundtrip", Math.round(ms / n * 100.0) / 100.0);
            return m;
        } finally {
            engine.release(out);
            engine.release(in);
        }
    }
}
