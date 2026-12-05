package spike;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** Palier 1 : vodozemac (Megolm) fonctionne dans Chicory, interpréteur et AOT. */
class Palier1Test {

    @ParameterizedTest(name = "aot={0}")
    @ValueSource(booleans = {false, true})
    void megolmRoundTrip(boolean aot) {
        try (WasmCrypto w = WasmTestSupport.load(aot);
             WasmCrypto.MegolmOutbound out = w.newOutbound();
             WasmCrypto.MegolmInbound in = w.newInbound(out.sessionKey)) {

            assertEquals(out.sessionId, in.sessionId);

            for (String text : new String[] {"Bonjour Tchap", "é à ü – 🔐 日本語", ""}) {
                String cipher = out.encrypt(text);
                assertNotEquals(text, cipher);
                assertEquals(text, in.decrypt(cipher));
            }
        }
    }

    @ParameterizedTest(name = "aot={0}")
    @ValueSource(booleans = {false, true})
    void megolmGrosVolumeEtTempsDeCalcul(boolean aot) {
        try (WasmCrypto w = WasmTestSupport.load(aot);
             WasmCrypto.MegolmOutbound out = w.newOutbound();
             WasmCrypto.MegolmInbound in = w.newInbound(out.sessionKey)) {

            int n = 200;
            String payload = "x".repeat(2_000);
            long t0 = System.nanoTime();
            for (int i = 0; i < n; i++) {
                assertEquals(payload, in.decrypt(out.encrypt(payload)));
            }
            long ms = (System.nanoTime() - t0) / 1_000_000;
            System.out.printf("[aot=%s] %d x (chiffrer+déchiffrer 2 Ko) : %d ms (%.2f ms/aller-retour)%n",
                    aot, n, ms, (double) ms / n);
        }
    }

    @Test
    void messageDEUneAutreSessionEstRefuse() {
        try (WasmCrypto w = WasmTestSupport.load(false);
             WasmCrypto.MegolmOutbound a = w.newOutbound();
             WasmCrypto.MegolmOutbound b = w.newOutbound();
             WasmCrypto.MegolmInbound inA = w.newInbound(a.sessionKey)) {

            String fromB = b.encrypt("secret de B");
            assertThrows(WasmCryptoException.class, () -> inA.decrypt(fromB));
        }
    }

    @Test
    void handleInconnuEtCleInvalide() {
        try (WasmCrypto w = WasmTestSupport.load(false)) {
            assertThrows(WasmCryptoException.class, () -> w.newInbound("pas-une-cle"));
            assertThrows(WasmCryptoException.class,
                    () -> w.call("megolm_outbound_encrypt", "{\"handle\":999,\"plaintext\":\"x\"}"));
        }
    }
}
