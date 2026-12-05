package spike;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Palier 0 : la chaîne Rust -> wasm32-wasip1 -> Chicory fonctionne.
 * Chaque test tourne en mode interpréteur (false) puis en mode AOT/bytecode (true).
 */
class Palier0Test {

    @ParameterizedTest(name = "aot={0}")
    @ValueSource(booleans = {false, true})
    void appelPurSansMemoire(boolean aot) {
        try (WasmCrypto w = WasmTestSupport.load(aot)) {
            assertEquals(42, w.add(40, 2));
            assertEquals(-1, w.add(Integer.MAX_VALUE, Integer.MIN_VALUE)); // wrapping_add
        }
    }

    @ParameterizedTest(name = "aot={0}")
    @ValueSource(booleans = {false, true})
    void marshallingJson(boolean aot) {
        try (WasmCrypto w = WasmTestSupport.load(aot)) {
            assertTrue(w.ping().get("pong").asBoolean());
            assertEquals("0.1.0", w.version().get("spike").asText());
        }
    }

    @ParameterizedTest(name = "aot={0}")
    @ValueSource(booleans = {false, true})
    void aleaWasiRandomGet(boolean aot) {
        try (WasmCrypto w = WasmTestSupport.load(aot)) {
            String a = w.randomPublicKey();
            String b = w.randomPublicKey();
            assertEquals(43, a.length(), "clé Curve25519 en base64 sans padding");
            assertNotEquals(a, b, "deux tirages doivent différer (WASI random_get)");
        }
    }

    @Test
    void operationInconnueRenvoieUneErreurPropre() {
        try (WasmCrypto w = WasmTestSupport.load(false)) {
            WasmCryptoException e = assertThrows(WasmCryptoException.class, () -> w.call("nope", "{}"));
            assertTrue(e.getMessage().contains("nope"));
        }
    }
}
