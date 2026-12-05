package spike;

import org.junit.jupiter.api.Assumptions;

import java.nio.file.Files;
import java.nio.file.Path;

final class WasmTestSupport {
    private WasmTestSupport() {}

    static Path wasmPath() {
        Path p = Path.of(System.getProperty("wasm.path", "../rust/target/wasm32-wasip1/release/crypto_wasm_spike.wasm"));
        Assumptions.assumeTrue(Files.isRegularFile(p),
                "Module Wasm introuvable (" + p.toAbsolutePath() + ") : lancer ./build.sh d'abord");
        return p;
    }

    static WasmCrypto load(boolean aot) {
        return WasmCrypto.load(wasmPath(), aot);
    }
}
