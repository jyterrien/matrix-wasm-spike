package fr.gouv.tchap.matrix.crypto.wasm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import fr.gouv.tchap.matrix.crypto.CryptoContext;
import fr.gouv.tchap.matrix.crypto.CryptoStateStore;
import fr.gouv.tchap.matrix.crypto.DecryptionResult;
import fr.gouv.tchap.matrix.event.MatrixEvent;
import fr.gouv.tchap.matrix.crypto.CryptoException;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Test de bout en bout du service de chiffrement avec un faux homeserver :
 * chaque variante (JVM, native...) l'étend en
 * fournissant son module Wasm. Les messages sont réellement chiffrés et
 * déchiffrés entre des appareils distincts.
 */
public abstract class AbstractCryptoEndToEndTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final String ROOM = "!salle:example.org";
	private static final String ALICE = "@alice:example.org";
	private static final String BOB = "@bob:example.org";
	private static final String CAROL = "@carol:example.org";

	protected abstract Supplier<WasmInvoker> invokerFactory();

	private final FakeHomeserver server = new FakeHomeserver();
	private final List<WasmCryptoService> started = new ArrayList<>();

	@AfterEach
	public void closeServices() {
		started.forEach(WasmCryptoService::close);
	}

	@Test
	public void aliceEncryptsAndBobDecrypts() throws Exception {
		server.setMembers(ROOM, ALICE, BOB);
		WasmCryptoService alice = boot(ALICE, "ALICEDEV");
		WasmCryptoService bob = boot(BOB, "BOBDEV");

		String encrypted = await(
				alice.encrypt(ROOM, "m.room.message", "{\"msgtype\":\"m.text\",\"body\":\"Bonjour Bob 🔐\"}"));
		assertFalse(encrypted.contains("Bonjour"), "le texte clair ne doit pas apparaître dans le contenu chiffré");
		assertTrue(encrypted.contains("m.megolm.v1.aes-sha2"));

		MatrixEvent event = encryptedEvent("$e1", ALICE, encrypted);
		assertEquals(DecryptionResult.Status.MISSING_KEY, await(bob.decrypt(event)).status(),
				"avant d'avoir reçu la clé de salon, Bob ne peut pas déchiffrer");

		await(bob.onSync(server.syncFor(BOB, "BOBDEV")));
		DecryptionResult result = await(bob.decrypt(event));
		assertEquals(DecryptionResult.Status.DECRYPTED, result.status(), result.error());
		assertEquals("m.room.message", result.eventType());
		assertEquals("Bonjour Bob 🔐", JSON.readTree(result.contentJson()).get("body").asText());
		assertTrue(result.senderCurve25519Key() != null && !result.senderCurve25519Key().isBlank());

		// la clé de salon est déjà partagée : le message suivant n'envoie plus de clé
		long sharesBefore = server.count("sendToDevice");
		String second = await(alice.encrypt(ROOM, "m.room.message", "{\"msgtype\":\"m.text\",\"body\":\"Deuxième\"}"));
		assertEquals(sharesBefore, server.count("sendToDevice"), "pas de nouveau partage de clé");
		DecryptionResult result2 = await(bob.decrypt(encryptedEvent("$e2", ALICE, second)));
		assertEquals("Deuxième", JSON.readTree(result2.contentJson()).get("body").asText());
		assertEquals(1, server.count("joined_members"), "la liste des membres est mise en cache");
	}

	@Test
	public void memberWhoLeftCannotReadLaterMessages() throws Exception {
		server.setMembers(ROOM, ALICE, BOB, CAROL);
		WasmCryptoService alice = boot(ALICE, "ALICEDEV");
		WasmCryptoService bob = boot(BOB, "BOBDEV");
		WasmCryptoService carol = boot(CAROL, "CAROLDEV");

		String first = await(
				alice.encrypt(ROOM, "m.room.message", "{\"msgtype\":\"m.text\",\"body\":\"avant le départ\"}"));
		await(bob.onSync(server.syncFor(BOB, "BOBDEV")));
		await(carol.onSync(server.syncFor(CAROL, "CAROLDEV")));
		assertTrue(await(bob.decrypt(encryptedEvent("$a", ALICE, first))).isDecrypted());
		assertTrue(await(carol.decrypt(encryptedEvent("$a", ALICE, first))).isDecrypted());

		// Bob quitte le salon ; le /sync d'Alice signale le changement de membres
		server.setMembers(ROOM, ALICE, CAROL);
		await(alice.onSync(server.syncFor(ALICE, "ALICEDEV", ROOM)));
		String later = await(
				alice.encrypt(ROOM, "m.room.message", "{\"msgtype\":\"m.text\",\"body\":\"après le départ\"}"));
		await(bob.onSync(server.syncFor(BOB, "BOBDEV")));
		await(carol.onSync(server.syncFor(CAROL, "CAROLDEV")));

		MatrixEvent event = encryptedEvent("$b", ALICE, later);
		assertTrue(await(carol.decrypt(event)).isDecrypted(), "Carol, toujours membre, déchiffre");
		assertEquals(DecryptionResult.Status.MISSING_KEY, await(bob.decrypt(event)).status(),
				"Bob, parti, ne reçoit pas la nouvelle clé de salon");
	}

	@Test
	public void decryptBeforeStartIsRefused() {
		WasmCryptoService service = new WasmCryptoService("test", invokerFactory());
		started.add(service);
		MatrixEvent event = encryptedEvent("$x", ALICE, "{\"algorithm\":\"m.megolm.v1.aes-sha2\"}");
		ExecutionException e = org.junit.jupiter.api.Assertions.assertThrows(ExecutionException.class,
				() -> service.decrypt(event).toCompletableFuture().get(30, TimeUnit.SECONDS));
		assertEquals("not_started", ((CryptoException) e.getCause()).code());
	}

	/**
	 * Mesure (ne vérifie rien), désactivée par défaut : {@code -Dtchap.bench=true}.
	 * Détecte notamment si des fonctions
	 * du module restées interprétées pèsent sur les chemins chauds.
	 * {@code -Dtchap.bench.members=10} règle la taille du salon.
	 * Pour tester le drapeau de la JVM :
	 * {@code -DargLine="-XX:-DontCompileHugeMethods"}.
	 */
	@Test
	public void timingReport() throws Exception {
		Assumptions.assumeTrue(Boolean.getBoolean("tchap.bench"), "mesure désactivée : -Dtchap.bench=true");
		int memberCount = Integer.getInteger("tchap.bench.members", 10);
		int messages = Integer.getInteger("tchap.bench.messages", 100);

		List<String> members = new ArrayList<>();
		members.add(ALICE);
		for (int i = 1; i < memberCount; i++) {
			members.add("@membre" + i + ":example.org");
		}
		server.setMembers(ROOM, members.toArray(new String[0]));

		long t = System.nanoTime();
		WasmCryptoService alice = boot(ALICE, "ALICEDEV");
		double startMs = ms(t);
		List<WasmCryptoService> others = new ArrayList<>();
		for (int i = 1; i < memberCount; i++) {
			others.add(boot(members.get(i), "DEV" + i));
		}

		String content = "{\"msgtype\":\"m.text\",\"body\":\"" + "x".repeat(200) + "\"}";
		t = System.nanoTime();
		String first = await(alice.encrypt(ROOM, "m.room.message", content));
		double firstMs = ms(t); // sessions Olm, réclamation de clés, partage de la clé de salon, chiffrement

		List<String> encrypted = new ArrayList<>();
		t = System.nanoTime();
		for (int i = 0; i < messages; i++) {
			encrypted.add(await(alice.encrypt(ROOM, "m.room.message", content)));
		}
		double encryptMs = ms(t) / messages;

		WasmCryptoService receiver = others.isEmpty() ? alice : others.get(0);
		String receiverId = members.size() > 1 ? members.get(1) : ALICE;
		String receiverDevice = members.size() > 1 ? "DEV1" : "ALICEDEV";
		t = System.nanoTime();
		await(receiver.onSync(server.syncFor(receiverId, receiverDevice)));
		double receiveKeyMs = ms(t);

		t = System.nanoTime();
		int decrypted = 0;
		for (int i = 0; i < messages; i++) {
			if (await(receiver.decrypt(encryptedEvent("$b" + i, ALICE, encrypted.get(i)))).isDecrypted()) {
				decrypted++;
			}
		}
		double decryptMs = ms(t) / messages;

		System.out.printf("[bench] salon de %d membres, %d messages de 200 caractères%n", memberCount, messages);
		System.out.printf("[bench] démarrage d'un service (start + 2 sync)  : %8.1f ms%n", startMs);
		System.out.printf("[bench] premier envoi (sessions + partage de clé) : %8.1f ms  (%d appareils)%n", firstMs,
				memberCount - 1);
		System.out.printf("[bench] envoi suivant (moyenne)                   : %8.2f ms%n", encryptMs);
		System.out.printf("[bench] réception de la clé de salon (onSync)     : %8.1f ms%n", receiveKeyMs);
		System.out.printf("[bench] déchiffrement (moyenne)                   : %8.2f ms  (%d/%d déchiffrés)%n",
				decryptMs, decrypted, messages);
		assertTrue(first.contains("m.megolm.v1.aes-sha2"));
	}

	private static double ms(long startNanos) {
		return (System.nanoTime() - startNanos) / 1_000_000.0;
	}

	// ------------------------------------------------------------------ aides

	private WasmCryptoService boot(String user, String device) throws Exception {
		WasmCryptoService service = new WasmCryptoService("test", invokerFactory());
		started.add(service);
		await(service
				.start(new CryptoContext(user, device, server.executorFor(user, device), new MemoryStore(), null)));
		await(service.onSync(server.syncFor(user, device))); // le serveur annonce 0 clé à usage unique : l'appareil en
																// publie
		await(service.onSync(server.syncFor(user, device)));
		return service;
	}

	// ------------------------------------------------------------------ état conservé

	private static final byte[] STATE_KEY = new byte[32];
	static {
		for (int i = 0; i < STATE_KEY.length; i++) {
			STATE_KEY[i] = (byte) (i + 1);
		}
	}

	@Test
	public void restartedDeviceKeepsItsIdentityAndItsRoomKeys() throws Exception {
		server.setMembers(ROOM, ALICE, BOB);
		WasmCryptoService alice = boot(ALICE, "ALICEDEV");
		MemoryStore bobState = new MemoryStore();
		WasmCryptoService bob = bootWith(BOB, "BOBDEV", bobState, STATE_KEY);

		String first = await(alice.encrypt(ROOM, "m.room.message", "{\"msgtype\":\"m.text\",\"body\":\"avant\"}"));
		String second = await(alice.encrypt(ROOM, "m.room.message", "{\"msgtype\":\"m.text\",\"body\":\"après\"}"));
		await(bob.onSync(server.syncFor(BOB, "BOBDEV"))); // Bob reçoit la clé de salon, puis s'arrête sans rien lire
		bob.close();

		// Même appareil, même état : le serveur refuserait de nouvelles clés à usage unique de mêmes identifiants
		WasmCryptoService bobAgain = bootWith(BOB, "BOBDEV", bobState, STATE_KEY);

		DecryptionResult one = await(bobAgain.decrypt(encryptedEvent("$e1", ALICE, first)));
		assertEquals(DecryptionResult.Status.DECRYPTED, one.status(), one.error());
		assertEquals("avant", JSON.readTree(one.contentJson()).get("body").asText());
		DecryptionResult two = await(bobAgain.decrypt(encryptedEvent("$e2", ALICE, second)));
		assertEquals("après", JSON.readTree(two.contentJson()).get("body").asText());
	}

	@Test
	public void stateIsEncryptedAtRest() throws Exception {
		server.setMembers(ROOM, ALICE, BOB);
		WasmCryptoService alice = boot(ALICE, "ALICEDEV");
		MemoryStore bobState = new MemoryStore();
		WasmCryptoService bob = bootWith(BOB, "BOBDEV", bobState, STATE_KEY);
		await(alice.encrypt(ROOM, "m.room.message", "{\"msgtype\":\"m.text\",\"body\":\"x\"}"));
		await(bob.onSync(server.syncFor(BOB, "BOBDEV")));

		assertTrue(bobState.snapshot().containsKey("cipher"));
		assertTrue(bobState.snapshot().containsKey("account"));
		assertTrue(bobState.snapshot().keySet().stream().anyMatch(k -> k.startsWith("igs:")), "la clé de salon est conservée");
		for (Map.Entry<String, byte[]> entry : bobState.snapshot().entrySet()) {
			String raw = new String(entry.getValue(), java.nio.charset.StandardCharsets.ISO_8859_1);
			assertFalse(raw.contains("example.org"), entry.getKey() + " ne doit rien contenir de lisible");
			assertFalse(raw.contains("BOBDEV"), entry.getKey() + " ne doit rien contenir de lisible");
		}
	}

	@Test
	public void stateWithAnotherKeyIsRefusedAndLeftUntouched() throws Exception {
		MemoryStore bobState = new MemoryStore();
		bootWith(BOB, "BOBDEV", bobState, STATE_KEY).close();
		Map<String, byte[]> before = bobState.snapshot();
		byte[] otherKey = Arrays.copyOf(STATE_KEY, STATE_KEY.length);
		otherKey[0] ^= 0x7f;

		CryptoException e = org.junit.jupiter.api.Assertions.assertThrows(CryptoException.class,
				() -> bootWith(BOB, "BOBDEV", bobState, otherKey));

		assertEquals("state_unreadable", e.code());
		assertEquals(before.keySet(), bobState.snapshot().keySet());
		for (String key : before.keySet()) {
			assertTrue(Arrays.equals(before.get(key), bobState.snapshot().get(key)), key + " modifié");
		}
	}

	@Test
	public void stateOfAnotherDeviceIsRefused() throws Exception {
		MemoryStore bobState = new MemoryStore();
		bootWith(BOB, "BOBDEV", bobState, STATE_KEY).close();

		CryptoException e = org.junit.jupiter.api.Assertions.assertThrows(CryptoException.class,
				() -> bootWith(BOB, "AUTREAPPAREIL", bobState, STATE_KEY));

		assertEquals("identity_mismatch", e.code());
	}

	@Test
	public void keyOfTheWrongSizeIsRefused() {
		CryptoException e = org.junit.jupiter.api.Assertions.assertThrows(CryptoException.class,
				() -> bootWith(BOB, "BOBDEV", new MemoryStore(), new byte[16]));

		assertEquals("invalid_store_key", e.code());
	}

	private WasmCryptoService bootWith(String user, String device, MemoryStore store, byte[] key) throws Exception {
		WasmCryptoService service = new WasmCryptoService("test", invokerFactory());
		started.add(service);
		await(service.start(new CryptoContext(user, device, server.executorFor(user, device), store, key)));
		await(service.onSync(server.syncFor(user, device)));
		await(service.onSync(server.syncFor(user, device)));
		return service;
	}

	private static MatrixEvent encryptedEvent(String id, String sender, String contentJson) {
		return new MatrixEvent(id, ROOM, sender, "m.room.encrypted", contentJson, Instant.now());
	}

	private static <T> T await(CompletionStage<T> stage) throws Exception {
		try {
			return stage.toCompletableFuture().get(120, TimeUnit.SECONDS);
		} catch (ExecutionException e) {
			if (e.getCause() instanceof Exception cause) {
				throw cause;
			}
			throw e;
		} catch (TimeoutException e) {
			throw new IOException("opération trop longue", e);
		}
	}

	private static final class MemoryStore implements CryptoStateStore {
		private final Map<String, byte[]> data = new HashMap<>();

		/** Copie du contenu, pour vérifier ce qui est écrit. */
		Map<String, byte[]> snapshot() {
			Map<String, byte[]> copy = new HashMap<>();
			data.forEach((k, v) -> copy.put(k, v.clone()));
			return copy;
		}

		@Override
		public Optional<byte[]> get(String key) {
			return Optional.ofNullable(data.get(key));
		}

		@Override
		public void put(String key, byte[] value) {
			data.put(key, value);
		}

		@Override
		public void delete(String key) {
			data.remove(key);
		}

		@Override
		public List<String> keys(String prefix) {
			return data.keySet().stream().filter(k -> k.startsWith(prefix)).toList();
		}
	}
}
