package fr.gouv.tchap.matrix.crypto.wasm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.gouv.tchap.matrix.client.MatrixRequestExecutor;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Homeserver Matrix minimal, en mémoire, juste ce qu'il faut au chiffrement :
 * publication et interrogation de clés,
 * réclamation de clés à usage unique, messages to-device, liste des membres.
 * Les requêtes passent par un
 * {@link MatrixRequestExecutor}, comme dans le vrai client.
 */
public final class FakeHomeserver {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final Pattern MEMBERS = Pattern.compile("/rooms/([^/]+)/joined_members");

	private final Map<String, Map<String, JsonNode>> devices = new HashMap<>();
	private final Map<String, Deque<Map.Entry<String, JsonNode>>> oneTimeKeys = new HashMap<>();
	/** Toutes les clés à usage unique jamais publiées, par appareil : elles ne peuvent plus changer de valeur. */
	private final Map<String, Map<String, JsonNode>> uploadedOneTimeKeys = new HashMap<>();
	private final Map<String, List<JsonNode>> toDevice = new HashMap<>();
	private final Map<String, Set<String>> members = new HashMap<>();
	private final List<String> requests = new ArrayList<>();
	private int syncCounter;

	public synchronized void setMembers(String roomId, String... users) {
		members.put(roomId, new LinkedHashSet<>(List.of(users)));
	}

	/**
	 * Nombre de requêtes reçues dont « METHODE chemin » contient {@code fragment}.
	 */
	public synchronized long count(String fragment) {
		return requests.stream().filter(r -> r.contains(fragment)).count();
	}

	public MatrixRequestExecutor executorFor(String userId, String deviceId) {
		return (method, path, body) -> {
			try {
				return CompletableFuture.completedFuture(handle(userId, deviceId, method, path, body));
			} catch (IOException | RuntimeException e) {
				return CompletableFuture.failedFuture(e);
			}
		};
	}

	/**
	 * Réponse {@code /sync} de cet appareil : compteur de clés, événements
	 * to-device en attente (qui sont consommés), et
	 * un événement {@code m.room.member} dans chaque salon de
	 * {@code memberChangedRooms}.
	 */
	public synchronized String syncFor(String userId, String deviceId, String... memberChangedRooms) {
		String key = userId + "|" + deviceId;
		ObjectNode sync = JSON.createObjectNode();
		sync.put("next_batch", "s" + (++syncCounter));
		sync.putObject("device_one_time_keys_count").put("signed_curve25519",
				oneTimeKeys.getOrDefault(key, new ArrayDeque<>()).size());
		ArrayNode events = sync.putObject("to_device").putArray("events");
		for (JsonNode e : toDevice.getOrDefault(key, new ArrayList<>())) {
			events.add(e);
		}
		toDevice.put(key, new ArrayList<>());
		ObjectNode lists = sync.putObject("device_lists");
		lists.putArray("changed");
		lists.putArray("left");
		if (memberChangedRooms.length > 0) {
			ObjectNode join = sync.putObject("rooms").putObject("join");
			for (String room : memberChangedRooms) {
				join.putObject(room).putObject("timeline").putArray("events").addObject().put("type", "m.room.member")
						.put("state_key", userId).put("sender", userId).putObject("content").put("membership", "join");
			}
		}
		return sync.toString();
	}

	private static ObjectNode child(ObjectNode parent, String name) {
		return parent.get(name) instanceof ObjectNode existing ? existing : parent.putObject(name);
	}

	private synchronized String handle(String userId, String deviceId, String method, String path, String body)
			throws IOException {
		requests.add(method + " " + path);
		JsonNode b = body == null ? null : JSON.readTree(body);

		if (path.endsWith("/keys/upload")) {
			JsonNode deviceKeys = b.get("device_keys");
			if (deviceKeys != null && deviceKeys.isNull()) {
				// Comme Synapse : un null explicite est refusé (un champ absent est accepté)
				throw new IOException("HTTP 400: {\"errcode\":\"M_INVALID_PARAM\",\"error\":\"device_keys must not be null\"}");
			}
			if (deviceKeys != null) {
				devices.computeIfAbsent(deviceKeys.get("user_id").asText(), u -> new HashMap<>())
						.put(deviceKeys.get("device_id").asText(), deviceKeys);
			}
			Deque<Map.Entry<String, JsonNode>> queue = oneTimeKeys.computeIfAbsent(userId + "|" + deviceId,
					k -> new ArrayDeque<>());
			// Comme Synapse : un identifiant de clé déjà publié avec une AUTRE valeur est refusé (même valeur : ignoré)
			Map<String, JsonNode> everUploaded = uploadedOneTimeKeys.computeIfAbsent(userId + "|" + deviceId,
					k -> new HashMap<>());
			Iterator<Map.Entry<String, JsonNode>> uploads = b.path("one_time_keys").fields();
			while (uploads.hasNext()) {
				Map.Entry<String, JsonNode> upload = uploads.next();
				JsonNode known = everUploaded.get(upload.getKey());
				if (known == null) {
					everUploaded.put(upload.getKey(), upload.getValue());
					queue.add(Map.entry(upload.getKey(), upload.getValue()));
				} else if (!known.equals(upload.getValue())) {
					throw new IOException("HTTP 400: {\"errcode\":\"M_UNKNOWN\",\"error\":\"One time key "
							+ upload.getKey() + " already exists.\"}");
				}
			}
			ObjectNode out = JSON.createObjectNode();
			out.putObject("one_time_key_counts").put("signed_curve25519", queue.size());
			return out.toString();
		}
		if (path.endsWith("/keys/query")) {
			ObjectNode out = JSON.createObjectNode();
			ObjectNode result = out.putObject("device_keys");
			b.get("device_keys").fieldNames().forEachRemaining(user -> {
				Map<String, JsonNode> known = devices.get(user);
				if (known != null) {
					ObjectNode perUser = result.putObject(user);
					known.forEach(perUser::set);
				}
			});
			out.putObject("failures");
			return out.toString();
		}
		if (path.endsWith("/keys/claim")) {
			ObjectNode out = JSON.createObjectNode();
			ObjectNode result = out.putObject("one_time_keys");
			b.get("one_time_keys").fields()
					.forEachRemaining(user -> user.getValue().fieldNames().forEachRemaining(device -> {
						Deque<Map.Entry<String, JsonNode>> queue = oneTimeKeys.get(user.getKey() + "|" + device);
						Map.Entry<String, JsonNode> claimed = queue == null ? null : queue.poll();
						if (claimed != null) {
							child(child(result, user.getKey()), device).set(claimed.getKey(), claimed.getValue());
						}
					}));
			out.putObject("failures");
			return out.toString();
		}
		if (path.contains("/sendToDevice/")) {
			String type = URLDecoder.decode(path.substring(path.indexOf("/sendToDevice/") + 14).split("/")[0],
					StandardCharsets.UTF_8);
			b.get("messages").fields().forEachRemaining(user -> user.getValue().fields().forEachRemaining(device -> {
				List<String> targets = "*".equals(device.getKey())
						? new ArrayList<>(devices.getOrDefault(user.getKey(), Map.of()).keySet())
						: List.of(device.getKey());
				for (String target : targets) {
					ObjectNode event = JSON.createObjectNode().put("type", type).put("sender", userId);
					event.set("content", device.getValue());
					toDevice.computeIfAbsent(user.getKey() + "|" + target, k -> new ArrayList<>()).add(event);
				}
			}));
			return "{}";
		}
		Matcher m = MEMBERS.matcher(path);
		if (m.find()) {
			String room = URLDecoder.decode(m.group(1), StandardCharsets.UTF_8);
			ObjectNode joined = JSON.createObjectNode().putObject("joined");
			members.getOrDefault(room, Set.of()).forEach(u -> joined.putObject(u).putNull("display_name"));
			return JSON.createObjectNode().set("joined", joined).toString();
		}
		throw new IllegalStateException("Requête non gérée par le faux homeserver : " + method + " " + path);
	}
}
