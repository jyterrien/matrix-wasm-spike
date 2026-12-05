package fr.gouv.tchap.matrix.crypto.wasm.jvm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.gouv.tchap.matrix.crypto.CryptoService;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;
import org.junit.jupiter.api.Test;

class ServiceDiscoveryTest {

	@Test
	void implementationIsFoundOnTheClasspath() {
		List<String> names = new ArrayList<>();
		for (CryptoService service : ServiceLoader.load(CryptoService.class)) {
			names.add(service.name());
			assertTrue(service.isAvailable());
			service.close(); // jamais démarrée : sans effet
		}
		assertEquals(List.of(WasmJvmCryptoService.NAME), names);
	}
}
