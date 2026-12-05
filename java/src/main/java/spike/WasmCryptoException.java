package spike;

/** Erreur renvoyée par le module Wasm (enveloppe {@code {"ok":false,"error":"..."}}). */
public class WasmCryptoException extends RuntimeException {
    public WasmCryptoException(String message) {
        super(message);
    }

    public WasmCryptoException(String message, Throwable cause) {
        super(message, cause);
    }
}
