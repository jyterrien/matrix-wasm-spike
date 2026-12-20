package fr.gouv.tchap.matrix.crypto.wasm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.gouv.tchap.matrix.crypto.CryptoContext;
import fr.gouv.tchap.matrix.crypto.CryptoException;
import fr.gouv.tchap.matrix.crypto.CryptoService;
import fr.gouv.tchap.matrix.crypto.CryptoStateStore;
import fr.gouv.tchap.matrix.crypto.DecryptionResult;
import fr.gouv.tchap.matrix.event.MatrixEvent;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Implémentation de {@link CryptoService} au-dessus du module Wasm
 * ({@code matrix-sdk-crypto}). Commune aux variantes
 * (JVM, native) : elles ne diffèrent que par la façon dont le module est
 * construit et chargé.
 *
 * <h2>Threads</h2> Le module Wasm n'est pas thread-safe : tous ses appels
 * passent par UN thread dédié. Les opérations qui
 * font des échanges réseau ({@link #start}, {@link #onSync}, {@link #encrypt})
 * sont de plus exécutées l'une après l'autre
 * (sinon deux « pompes » enverraient deux fois la même requête).
 * {@link #decrypt} ne fait aucun échange réseau : il
 * s'intercale entre elles. Les résultats sont rendus sur l'exécuteur de rappel,
 * jamais sur le thread crypto.
 *
 * <h2>Invariants du module</h2> {@code matrix-sdk-crypto} suppose un
 * environnement JavaScript ; ici les minuteurs et le
 * lancement de tâches sont remplacés (voir le patch de
 * {@code matrix-sdk-common}). Conséquence : on ne demande des
 * sessions ou le partage d'une clé qu'une fois toutes les requêtes
 * {@code /keys/query} en attente exécutées, ce que fait
 * {@link #prepareRoom}. Une trappe Wasm rend le service inutilisable
 * ({@code broken}) : il faut le recréer.
 */
public class WasmCryptoService implements CryptoService {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final String API = "/_matrix/client/v3";
	private static final int MAX_PUMP_ROUNDS = 8;
	private static final int MAX_CLAIM_ROUNDS = 5;

	private final String name;
	private static final System.Logger LOG = System.getLogger(WasmCryptoService.class.getName());

	private final Supplier<WasmInvoker> invokerFactory;
	private final Executor callbacks;
	private final ExecutorService cryptoThread = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "tchap-crypto");
		t.setDaemon(true);
		return t;
	});

	private final Object queueLock = new Object();
	private CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);
	private final Map<String, RoomMembers> rooms = new ConcurrentHashMap<>();

	private volatile WasmInvoker invoker; // lu et écrit sur le thread crypto
	private volatile CryptoContext context;
	private volatile boolean started;
	private volatile Throwable fatal;

	private record RoomMembers(Set<String> members, boolean stale) {
		RoomMembers markStale() {
			return new RoomMembers(members, true);
		}
	}

	/**
	 * @param name
	 *                       nom de l'implémentation
	 * @param invokerFactory
	 *                       crée l'appel du module Wasm ; appelée une fois, sur le
	 *                       thread crypto, dans {@link #start}
	 */
	public WasmCryptoService(String name, Supplier<WasmInvoker> invokerFactory) {
		this(name, invokerFactory, ForkJoinPool.commonPool());
	}

	/**
	 * @param callbacks
	 *                  exécuteur sur lequel les résultats sont rendus (ex. le
	 *                  contexte Vert.x de l'application)
	 */
	public WasmCryptoService(String name, Supplier<WasmInvoker> invokerFactory, Executor callbacks) {
		this.name = Objects.requireNonNull(name);
		this.invokerFactory = Objects.requireNonNull(invokerFactory);
		this.callbacks = Objects.requireNonNull(callbacks);
	}

	@Override
	public String name() {
		return name;
	}

	// ------------------------------------------------------------------ API

	@Override
	public CompletionStage<Void> start(CryptoContext ctx) {
		Objects.requireNonNull(ctx, "context is required");
		return enqueue(() -> {
			if (started || context != null) {
				return CompletableFuture
						.failedFuture(new IllegalStateException("Le service de chiffrement est déjà démarré"));
			}
			this.context = ctx;
			// La lecture de l'état bloque : elle se fait sur le thread crypto, comme le contrat de CryptoStateStore
			return CompletableFuture.supplyAsync(() -> {
				this.invoker = invokerFactory.get();
				return machineNewRequest(ctx);
			}, cryptoThread).thenCompose(request -> call("machine_new", request)).thenAccept(this::logRestore)
					.thenCompose(v -> pump()).thenRun(() -> started = true);
		});
	}

	@Override
	public CompletionStage<Void> onSync(String syncResponseJson) {
		Objects.requireNonNull(syncResponseJson, "syncResponseJson is required");
		return enqueue(() -> {
			requireStarted();
			String request = "{\"sync\":" + syncResponseJson + "}";
			return CompletableFuture.supplyAsync(() -> callNow("receive_sync", request), cryptoThread)
					.thenCompose(data -> {
						for (JsonNode room : data.path("member_changed_rooms")) {
							rooms.computeIfPresent(room.asText(), (k, v) -> v.markStale());
						}
						return pump();
					});
		});
	}

	@Override
	public CompletionStage<String> encrypt(String roomId, String eventType, String contentJson) {
		Objects.requireNonNull(roomId, "roomId is required");
		Objects.requireNonNull(eventType, "eventType is required");
		Objects.requireNonNull(contentJson, "contentJson is required");
		return enqueue(() -> {
			requireStarted();
			JsonNode content;
			try {
				content = JSON.readTree(contentJson);
			} catch (IOException e) {
				return CompletableFuture
						.failedFuture(new IllegalArgumentException("contentJson n'est pas du JSON valide", e));
			}
			return ensureMembers(roomId).thenCompose(members -> prepareRoom(roomId, members))
					.thenCompose(v -> call("encrypt",
							obj().put("room_id", roomId).put("event_type", eventType).set("content", content)))
					.thenApply(data -> data.get("content").toString());
		});
	}

	@Override
	public CompletionStage<DecryptionResult> decrypt(MatrixEvent event) {
		Objects.requireNonNull(event, "event is required");
		CompletableFuture<DecryptionResult> result = CompletableFuture.supplyAsync(() -> decryptNow(event),
				cryptoThread);
		return onCallbackExecutor(result);
	}

	@Override
	public void close() {
		cryptoThread.shutdown();
		try {
			cryptoThread.awaitTermination(5, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		WasmInvoker inv = invoker;
		if (inv != null) {
			inv.close();
			invoker = null;
		}
	}

	// ------------------------------------------------------------------ opérations

	/**
	 * Exécute toutes les requêtes que la machine veut émettre, jusqu'à ce qu'il n'y
	 * en ait plus.
	 */
	private CompletionStage<Void> pump() {
		return pumpRound(0);
	}

	private CompletionStage<Void> pumpRound(int round) {
		if (round >= MAX_PUMP_ROUNDS) {
			return CompletableFuture
					.failedFuture(new CryptoException("pump_overflow", "Trop de tours d'émission de requêtes"));
		}
		return call("outgoing_requests", obj()).thenCompose(data -> {
			JsonNode requests = data.path("requests");
			if (requests.isEmpty()) {
				return CompletableFuture.completedFuture(null);
			}
			return runAll(requests).thenCompose(v -> pumpRound(round + 1));
		});
	}

	/**
	 * Exécute les requêtes l'une après l'autre ; la première qui échoue arrête
	 * tout.
	 */
	private CompletionStage<Void> runAll(Iterable<JsonNode> requests) {
		CompletionStage<Void> chain = CompletableFuture.completedFuture(null);
		for (JsonNode request : requests) {
			chain = chain.thenCompose(v -> execute(request));
		}
		return chain;
	}

	private CompletionStage<Void> execute(JsonNode request) {
		String method = request.get("method").asText();
		String path = request.get("path").asText();
		String requestId = request.get("request_id").asText();
		String kind = request.get("kind").asText();
		String body = requestBody(kind, request.get("body"));
		return context.requests().request(method, path, body)
				.thenCompose(response -> call("mark_request_as_sent",
						obj().put("request_id", requestId).put("kind", kind).put("response",
								response == null ? "{}" : response)))
				.thenApply(v -> null);
	}

	/**
	 * Corps à envoyer pour une requête émise par le module. Pour
	 * {@code keys_upload}, les champs {@code null} sont retirés : une fois
	 * l'appareil publié, le module n'envoie plus que des clés à usage unique, avec
	 * {@code "device_keys": null}, ce que Synapse refuse
	 * ({@code M_INVALID_PARAM: device_keys must not be null}). Le nœud reçu n'est
	 * pas modifié.
	 */
	static String requestBody(String kind, JsonNode bodyNode) {
		if (bodyNode == null || bodyNode.isNull()) {
			return null;
		}
		if ("keys_upload".equals(kind) && bodyNode instanceof ObjectNode object) {
			ObjectNode copy = object.deepCopy();
			List<String> nulls = new ArrayList<>();
			copy.fieldNames().forEachRemaining(name -> {
				if (copy.get(name).isNull()) {
					nulls.add(name);
				}
			});
			copy.remove(nulls);
			return copy.toString();
		}
		return bodyNode.toString();
	}

	/**
	 * Membres du salon : mis en cache, rechargés quand un {@code /sync} signale un
	 * changement. Si quelqu'un est parti, la
	 * clé de salon est abandonnée : la suivante ne sera partagée qu'avec les
	 * membres actuels.
	 */
	private CompletionStage<Set<String>> ensureMembers(String roomId) {
		RoomMembers known = rooms.get(roomId);
		if (known != null && !known.stale()) {
			return CompletableFuture.completedFuture(known.members());
		}
		String path = API + "/rooms/" + encode(roomId) + "/joined_members";
		return context.requests().request("GET", path, null).thenCompose(body -> {
			Set<String> fresh = new LinkedHashSet<>();
			try {
				Iterator<String> names = JSON.readTree(body).path("joined").fieldNames();
				names.forEachRemaining(fresh::add);
			} catch (IOException e) {
				return CompletableFuture
						.failedFuture(new CryptoException("invalid_response", "Réponse joined_members illisible", e));
			}
			boolean someoneLeft = known != null && !fresh.containsAll(known.members());
			rooms.put(roomId, new RoomMembers(fresh, false));
			if (!someoneLeft) {
				return CompletableFuture.completedFuture(fresh);
			}
			return call("discard_room_key", obj().put("room_id", roomId)).thenApply(v -> fresh);
		});
	}

	/**
	 * Prépare l'envoi : suivi des appareils des membres, requêtes de clés, sessions
	 * Olm manquantes, partage de la clé de
	 * salon. L'ordre compte (voir la documentation de la classe) :
	 * {@code /keys/query} d'abord.
	 */
	private CompletionStage<Void> prepareRoom(String roomId, Collection<String> members) {
		ObjectNode users = obj().set("users", array(members));
		return call("update_tracked_users", users).thenCompose(v -> pump()).thenCompose(v -> claimMissing(members, 0))
				.thenCompose(v -> call("share_room_key", obj().put("room_id", roomId).set("users", array(members))))
				.thenCompose(data -> runAll(data.path("requests")));
	}

	private CompletionStage<Void> claimMissing(Collection<String> members, int round) {
		if (round >= MAX_CLAIM_ROUNDS) {
			return CompletableFuture
					.failedFuture(new CryptoException("claim_overflow", "Trop de tours de réclamation de clés"));
		}
		return call("get_missing_sessions", obj().set("users", array(members))).thenCompose(data -> {
			JsonNode request = data.path("request");
			if (request.isNull() || request.isMissingNode()) {
				return CompletableFuture.completedFuture(null);
			}
			return execute(request).thenCompose(v -> claimMissing(members, round + 1));
		});
	}

	private DecryptionResult decryptNow(MatrixEvent event) {
		if (!started) {
			throw new CryptoException("not_started", "Le service de chiffrement n'est pas démarré");
		}
		JsonNode content;
		try {
			content = JSON.readTree(event.content());
		} catch (IOException e) {
			return DecryptionResult.failed("contenu de l'événement illisible : " + e.getMessage());
		}
		ObjectNode ev = obj().put("type", event.type()).put("event_id", event.eventId()).put("sender", event.sender())
				.put("origin_server_ts", event.timestamp() == null ? 0L : event.timestamp().toEpochMilli());
		ev.set("content", content);
		try {
			JsonNode data = callNow("decrypt", obj().put("room_id", event.roomId()).set("event", ev).toString());
			JsonNode clear = data.path("event");
			return DecryptionResult.decrypted(clear.path("type").asText(null), clear.path("content").toString(),
					textOrNull(data, "sender_curve25519_key"), textOrNull(data, "claimed_ed25519_key"));
		} catch (CryptoException e) {
			return switch (e.code()) {
				case "missing_room_key" -> DecryptionResult.missingKey(e.getMessage());
				case "decryption_failed", "invalid_request" -> DecryptionResult.failed(e.getMessage());
				default -> throw e;
			};
		}
	}

	// ------------------------------------------------------------------ mécanique

	/** Clés du magasin que le module sait relire ; les autres (d'une autre version, d'un autre usage) sont ignorées. */
	private static boolean isModuleKey(String key) {
		return key.equals("cipher") || key.equals("account") || key.startsWith("session:") || key.startsWith("igs:");
	}

	/**
	 * Requête {@code machine_new} : identité, et, si l'application fournit une clé, la clé et tout l'état relu du
	 * magasin. Sans clé, l'état n'est pas conservé.
	 */
	private ObjectNode machineNewRequest(CryptoContext ctx) {
		ObjectNode request = obj().put("user_id", ctx.userId()).put("device_id", ctx.deviceId());
		byte[] key = ctx.storeKey();
		if (key == null) {
			return request;
		}
		try {
			request.put("store_key", Base64.getEncoder().encodeToString(key));
			ObjectNode state = request.putObject("state");
			CryptoStateStore store = ctx.store();
			for (String name : store.keys("")) {
				if (isModuleKey(name)) {
					store.get(name).ifPresent(value -> state.put(name, Base64.getEncoder().encodeToString(value)));
				}
			}
			return request;
		} catch (RuntimeException e) {
			throw new CryptoException("store_failed", "Lecture de l'état du chiffrement impossible : " + e.getMessage(),
					e);
		} finally {
			Arrays.fill(key, (byte) 0);
		}
	}

	private void logRestore(JsonNode created) {
		if (!created.path("persistent").asBoolean(false)) {
			LOG.log(System.Logger.Level.INFO,
					"Encryption state is not persisted (no store key): a restart creates a new identity");
			return;
		}
		JsonNode restored = created.path("restored");
		if (!restored.path("account").asBoolean(false)) {
			LOG.log(System.Logger.Level.INFO, "New encryption identity created");
			return;
		}
		LOG.log(System.Logger.Level.INFO, "Encryption state restored ({0} Olm session(s), {1} room key(s))",
				restored.path("sessions").asInt(), restored.path("group_sessions").asInt());
		if (restored.path("skipped").asInt() > 0) {
			LOG.log(System.Logger.Level.WARNING, "{0} unreadable item(s) of the encryption state were ignored",
					restored.path("skipped").asInt());
		}
	}

	/**
	 * Applique au magasin les écritures consignées par le module (clé {@code store_ops}). Avant d'utiliser le
	 * résultat de l'opération : l'état durable doit être écrit avant que les clés ne soient publiées. Un échec
	 * d'écriture rend le service inutilisable : continuer ferait publier des clés absentes de l'état conservé.
	 */
	private void applyStoreOps(JsonNode ops) {
		if (!ops.isArray() || ops.isEmpty() || context == null) {
			return;
		}
		CryptoStateStore store = context.store();
		try {
			for (JsonNode op : ops) {
				String key = op.path("key").asText();
				switch (op.path("op").asText()) {
					case "put" -> store.put(key, Base64.getDecoder().decode(op.path("value").asText()));
					case "delete" -> store.delete(key);
					default -> throw new IllegalStateException("écriture inconnue : " + op.path("op").asText());
				}
			}
		} catch (RuntimeException e) {
			fatal = e;
			throw new CryptoException("store_failed",
					"Écriture de l'état du chiffrement impossible, le service est arrêté : " + e.getMessage(), e);
		}
	}

	private void requireStarted() {
		if (!started) {
			throw new CryptoException("not_started", "Le service de chiffrement n'est pas démarré");
		}
	}

	private CompletionStage<JsonNode> call(String op, JsonNode request) {
		String json = request.toString();
		return CompletableFuture.supplyAsync(() -> callNow(op, json), cryptoThread);
	}

	/**
	 * Appel du module, À FAIRE SUR LE THREAD CRYPTO. Rend le champ {@code data} ou
	 * lève une {@link CryptoException}.
	 */
	private JsonNode callNow(String op, String requestJson) {
		if (fatal != null) {
			throw new CryptoException("broken",
					"Le module de chiffrement a planté et ne peut plus être utilisé : " + fatal.getMessage(), fatal);
		}
		WasmInvoker inv = invoker;
		if (inv == null) {
			throw new CryptoException("not_started", "Le service de chiffrement n'est pas démarré");
		}
		String raw;
		try {
			raw = inv.invoke(op, requestJson);
		} catch (RuntimeException e) {
			// Une trappe Wasm (panique) laisse l'état du module incohérent : on n'y touche
			// plus.
			fatal = e;
			throw new CryptoException("broken", "Trappe du module Wasm pendant « " + op + " » : " + e.getMessage(), e);
		}
		JsonNode envelope;
		try {
			envelope = JSON.readTree(raw);
		} catch (IOException e) {
			throw new CryptoException("bad_response", "Réponse du module Wasm illisible", e);
		}
		applyStoreOps(envelope.path("store_ops"));
		if (!envelope.path("ok").asBoolean(false)) {
			throw new CryptoException(envelope.path("code").asText("error"),
					envelope.path("error").asText("erreur du module Wasm"));
		}
		return envelope.get("data");
	}

	/**
	 * Met l'opération à la suite des précédentes ; une erreur n'empêche pas les
	 * suivantes.
	 */
	private <T> CompletionStage<T> enqueue(Supplier<CompletionStage<T>> operation) {
		CompletableFuture<T> next;
		synchronized (queueLock) {
			next = tail.thenCompose(v -> operation.get());
			tail = next.handle((v, e) -> null);
		}
		return onCallbackExecutor(next);
	}

	private <T> CompletableFuture<T> onCallbackExecutor(CompletableFuture<T> source) {
		CompletableFuture<T> out = new CompletableFuture<>();
		source.whenComplete((value, error) -> callbacks.execute(() -> {
			if (error != null) {
				out.completeExceptionally(unwrap(error));
			} else {
				out.complete(value);
			}
		}));
		return out;
	}

	private static Throwable unwrap(Throwable t) {
		while (t instanceof CompletionException && t.getCause() != null) {
			t = t.getCause();
		}
		return t;
	}

	private static ObjectNode obj() {
		return JSON.createObjectNode();
	}

	private static ArrayNode array(Collection<String> values) {
		ArrayNode array = JSON.createArrayNode();
		values.forEach(array::add);
		return array;
	}

	private static String textOrNull(JsonNode node, String field) {
		JsonNode v = node.get(field);
		return v == null || v.isNull() ? null : v.asText();
	}

	private static String encode(String segment) {
		return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
	}
}
