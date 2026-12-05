package spike.olm;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Palier 2 (amorce) : OlmMachine de matrix-sdk-crypto (store en mémoire) dans Chicory.
 * Mode interpréteur par défaut ; AOT (compilation en bytecode d'un module d'environ 1 Mo, potentiellement long) :
 * mvn test -Daot=true
 */
class Palier2Test {

    private static boolean aot() {
        return Boolean.parseBoolean(System.getProperty("aot", "false"));
    }

    @Test
    void machineIdentiteEtRequetesSortantes() throws IOException {
        try (OlmWasmHost host = new OlmWasmHost(aot())) {
            assertTrue(host.call("ping", "{}").get("pong").asBoolean());

            long t0 = System.nanoTime();
            host.call("machine_new", "{\"user_id\":\"@alice:example.org\",\"device_id\":\"ALICEDEVICE\"}");
            System.out.printf("[aot=%s] OlmMachine créée en %d ms%n", aot(), (System.nanoTime() - t0) / 1_000_000);

            JsonNode keys = host.call("identity_keys", "{}");
            assertEquals(43, keys.get("ed25519").asText().length());
            assertEquals(43, keys.get("curve25519").asText().length());

            // Une machine neuve doit réclamer au moins l'envoi de ses clés (keys/upload)
            JsonNode reqs = host.call("outgoing_requests", "{}");
            assertTrue(reqs.get("count").asInt() >= 1, "au moins une requête sortante attendue");
            System.out.println("requêtes sortantes : " + reqs);
        }
    }

    @Test
    void identifiantInvalideRenvoieUneErreur() throws IOException {
        try (OlmWasmHost host = new OlmWasmHost(false)) {
            assertThrows(IllegalArgumentException.class,
                    () -> host.call("machine_new", "{\"user_id\":\"pas-un-user\",\"device_id\":\"X\"}"));
        }
    }

    @Test
    void deuxMachinesSuccessivesOntDesClesDifferentes() throws IOException {
        try (OlmWasmHost host = new OlmWasmHost(false)) {
            host.call("machine_new", "{\"user_id\":\"@a:example.org\",\"device_id\":\"D1\"}");
            String k1 = host.call("identity_keys", "{}").get("curve25519").asText();
            host.call("machine_new", "{\"user_id\":\"@a:example.org\",\"device_id\":\"D2\"}");
            String k2 = host.call("identity_keys", "{}").get("curve25519").asText();
            assertNotEquals(k1, k2);
        }
    }
    @Test
    void conversationsOlmEtPartageDeCle() throws IOException {
        try (OlmWasmHost host = new OlmWasmHost(aot())) {
            // Deux comptes, session Olm, premier message PreKey, puis messages en alternance (ratchet)
            long t0 = System.nanoTime();
            host.call("olm_session_bench", "{\"rounds\":3,\"messages\":4}");
            System.out.printf("[aot=%s] 3 conversations Olm : %d ms%n", aot(), (System.nanoTime() - t0) / 1_000_000);

            // Équivalent du partage d'une clé de salon avec N appareils : N sessions sortantes + N chiffrements
            host.call("olm_fanout_prepare", "{\"devices\":10}");
            t0 = System.nanoTime();
            assertEquals(10, host.call("olm_fanout_run", "{}").get("sessions").asInt());
            System.out.printf("[aot=%s] partage de clé vers 10 appareils : %d ms%n", aot(), (System.nanoTime() - t0) / 1_000_000);
        }
    }

    @Test
    void partageSansPreparationRenvoieUneErreur() throws IOException {
        try (OlmWasmHost host = new OlmWasmHost(false)) {
            assertThrows(IllegalArgumentException.class, () -> host.call("olm_fanout_run", "{}"));
        }
    }
}
