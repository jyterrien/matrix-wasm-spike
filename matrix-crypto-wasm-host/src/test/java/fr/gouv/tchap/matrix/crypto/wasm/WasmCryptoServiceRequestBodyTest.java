package fr.gouv.tchap.matrix.crypto.wasm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import org.junit.jupiter.api.Test;

/** Corps des requêtes émises par le module, tel qu'envoyé au homeserver. */
class WasmCryptoServiceRequestBodyTest {

	private static final ObjectMapper JSON = new ObjectMapper();

	private static JsonNode json(String text) throws IOException {
		return JSON.readTree(text);
	}

	@Test
	void keysUpload_dropsNullDeviceKeys_andKeepsTheRest() throws IOException {
		JsonNode body = json("{\"device_keys\":null,\"one_time_keys\":{\"signed_curve25519:AAA\":{\"key\":\"k\"}},"
				+ "\"fallback_keys\":{}}");

		JsonNode sent = json(WasmCryptoService.requestBody("keys_upload", body));

		assertEquals(false, sent.has("device_keys"));
		assertEquals("k", sent.path("one_time_keys").path("signed_curve25519:AAA").path("key").asText());
		assertEquals(true, sent.has("fallback_keys"));
	}

	@Test
	void keysUpload_keepsDeviceKeysWhenPresent() throws IOException {
		JsonNode body = json("{\"device_keys\":{\"user_id\":\"@u:s\"},\"one_time_keys\":{}}");

		JsonNode sent = json(WasmCryptoService.requestBody("keys_upload", body));

		assertEquals("@u:s", sent.path("device_keys").path("user_id").asText());
	}

	@Test
	void keysUpload_doesNotModifyTheReceivedNode() throws IOException {
		JsonNode body = json("{\"device_keys\":null,\"one_time_keys\":{}}");

		WasmCryptoService.requestBody("keys_upload", body);

		assertEquals(true, body.has("device_keys"));
	}

	@Test
	void otherKinds_areSentAsReceived() throws IOException {
		JsonNode body = json("{\"a\":null,\"b\":1}");

		assertEquals("{\"a\":null,\"b\":1}", WasmCryptoService.requestBody("room_message", body));
		assertEquals("{\"a\":null,\"b\":1}", WasmCryptoService.requestBody("keys_query", body));
	}

	@Test
	void absentOrNullBody_isNull() throws IOException {
		assertNull(WasmCryptoService.requestBody("keys_upload", null));
		assertNull(WasmCryptoService.requestBody("keys_upload", json("null")));
	}
}
