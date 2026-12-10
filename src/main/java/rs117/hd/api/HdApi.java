package rs117.hd.api;

import com.google.common.collect.MapMaker;
import java.lang.ref.WeakReference;
import java.util.Map;
import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Model;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.PluginMessage;

/**
 * Lets other plugins send commands to 117 HD through RuneLite's {@link PluginMessage}:
 * - namespace: "117hd:v1.0:<sender-id>"
 * - name: "command:<command>[:<message-id>]"
 * - data: the command's parameters
 * When a message ID is given, the outcome is sent back to "117hd:v1.0:117hd:<sender-id>"
 * as "result:<command>:<message-id>". Errors are always sent back, as "error:<command>[:<message-id>]"
 * with a "message" entry.
 * <p>
 * Commands:
 * - ping: no parameters. Lets a plugin check whether this version of 117 HD supports the API.
 * - setObjectId: "models" is a {@link Model}[], "objectId" is the object ID whose model override
 *   they should be drawn with, or -1 to clear it. Meant for models drawn through a RuneLiteObject,
 *   which carries no object ID of its own. The optional "uvModel" is the same model at rest, with the
 *   same vertices and faces. Generated UVs are then taken from it, so textures stay in place on posed models.
 *   Models lit through RuneLite's API carry no vertex normals, so smooth ones are worked out for them here, once.
 */
@Slf4j
@Singleton
public class HdApi {
	private static final String NAMESPACE = "117hd:v1.0";
	private static final String SELF = "117hd";

	@RequiredArgsConstructor
	private static final class ObjectModel {
		final int objectId;
		// Weak, since the UV model is usually also a key in the map
		@Nullable
		final WeakReference<Model> uvModel;
		// Smooth vertex normals { x, y, z } for a model without its own
		@Nullable
		final int[][] normals;
	}

	@Inject
	private EventBus eventBus;

	// Weak identity keys, so models a plugin forgets to clear aren't kept alive. Read from render threads.
	private final Map<Model, ObjectModel> objectModels = new MapMaker().weakKeys().makeMap();

	public void startUp() {
		eventBus.register(this);
	}

	public void shutDown() {
		eventBus.unregister(this);
		objectModels.clear();
	}

	/**
	 * Returns the object ID another plugin assigned to the model, or -1 if none.
	 */
	public int getObjectId(Model model) {
		if (objectModels.isEmpty())
			return -1;
		var entry = objectModels.get(model);
		return entry == null ? -1 : entry.objectId;
	}

	/**
	 * Returns smooth vertex normals { x, y, z } worked out for a model registered without its own, or null.
	 */
	@Nullable
	public int[][] getNormals(Model model) {
		if (objectModels.isEmpty())
			return null;
		var entry = objectModels.get(model);
		return entry == null ? null : entry.normals;
	}

	/**
	 * Returns the model to generate UVs from: the at-rest model another plugin supplied, or else the model itself.
	 */
	public Model getUvModel(Model model) {
		if (objectModels.isEmpty())
			return model;
		var entry = objectModels.get(model);
		Model uvModel = entry == null || entry.uvModel == null ? null : entry.uvModel.get();
		return uvModel == null ? model : uvModel;
	}

	@Subscribe
	public void onPluginMessage(PluginMessage message) {
		// Our own replies carry a target ID, so only "117hd:v1.0:<sender-id>[:117hd]" is for us
		String[] namespace = message.getNamespace().split(":");
		if (namespace.length < 3 || namespace.length > 4 || !message.getNamespace().startsWith(NAMESPACE + ":"))
			return;
		if (namespace.length == 4 && !namespace[3].equals(SELF))
			return;

		String sender = namespace[2];
		String[] name = message.getName().split(":", 3);
		String command = name.length > 1 ? name[1] : "";
		String messageId = name.length > 2 ? name[2] : null;
		if (!name[0].equals("command") || command.isEmpty()) {
			reply(sender, "error", command, messageId, "Expected a name like \"command:<command>[:<message-id>]\"");
			return;
		}

		Map<String, Object> data = message.getData();
		switch (command) {
			case "ping":
				break;
			case "setObjectId": {
				Object models = data.get("models");
				Object objectId = data.get("objectId");
				Object uvModel = data.get("uvModel");
				if (!(models instanceof Model[]) || !(objectId instanceof Integer) || uvModel != null && !(uvModel instanceof Model)) {
					reply(
						sender,
						"error",
						command,
						messageId,
						"Expected \"models\" to be a Model[], \"objectId\" an Integer and the optional \"uvModel\" a Model"
					);
					return;
				}

				int id = (int) objectId;
				Model rest = (Model) uvModel;
				var restRef = rest == null ? null : new WeakReference<>(rest);
				for (Model model : (Model[]) models) {
					if (model == null)
						continue;
					if (id == -1) {
						objectModels.remove(model);
						continue;
					}
					// UVs can only be taken from a model with matching vertices and faces
					boolean matches = rest != null &&
						rest.getVerticesCount() == model.getVerticesCount() &&
						rest.getFaceCount() == model.getFaceCount();
					int[][] normals = model.getVertexNormalsX() == null ? smoothNormals(model) : null;
					objectModels.put(model, new ObjectModel(id, matches ? restRef : null, normals));
				}
				log.debug("API: {} set {} models to object {}", sender, ((Model[]) models).length, id);
				break;
			}
			default:
				reply(sender, "error", command, messageId, "Unknown command");
				return;
		}

		if (messageId != null)
			reply(sender, "result", command, messageId, null);
	}

	/**
	 * Each vertex's normal as the sum of its faces' unit normals, scaled to 2048 like SceneUploader's face normals.
	 * Faces collapsed to a point add nothing.
	 */
	private static int[][] smoothNormals(Model model) {
		final float[] x = model.getVerticesX();
		final float[] y = model.getVerticesY();
		final float[] z = model.getVerticesZ();
		final int[] a = model.getFaceIndices1();
		final int[] b = model.getFaceIndices2();
		final int[] c = model.getFaceIndices3();
		int vertexCount = model.getVerticesCount();
		float[] sum = new float[vertexCount * 3];
		for (int f = 0; f < model.getFaceCount(); f++) {
			float e0x = x[b[f]] - x[a[f]], e0y = y[b[f]] - y[a[f]], e0z = z[b[f]] - z[a[f]];
			float e1x = x[c[f]] - x[a[f]], e1y = y[c[f]] - y[a[f]], e1z = z[c[f]] - z[a[f]];
			float nx = e0y * e1z - e0z * e1y;
			float ny = e0z * e1x - e0x * e1z;
			float nz = e0x * e1y - e0y * e1x;
			float length = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
			if (length == 0)
				continue;
			for (int v : new int[] { a[f], b[f], c[f] }) {
				sum[v * 3] += nx / length;
				sum[v * 3 + 1] += ny / length;
				sum[v * 3 + 2] += nz / length;
			}
		}
		int[][] normals = new int[3][vertexCount];
		for (int v = 0; v < vertexCount; v++) {
			float length = (float) Math.sqrt(sum[v * 3] * sum[v * 3] + sum[v * 3 + 1] * sum[v * 3 + 1] + sum[v * 3 + 2] * sum[v * 3 + 2]);
			if (length == 0)
				continue;
			for (int i = 0; i < 3; i++)
				normals[i][v] = (int) (sum[v * 3 + i] / length * 2048);
		}
		return normals;
	}

	private void reply(String target, String type, String command, @Nullable String messageId, @Nullable String error) {
		String name = type + ":" + command + (messageId == null ? "" : ":" + messageId);
		Map<String, Object> data = error == null ? Map.of() : Map.of("message", error);
		if (error != null)
			log.debug("API error for {}: {}: {}", target, name, error);
		eventBus.post(new PluginMessage(NAMESPACE + ":" + SELF + ":" + target, name, data));
	}
}
