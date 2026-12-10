package rs117.hd.api;

import com.google.inject.Guice;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import net.runelite.api.Model;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.PluginMessage;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import rs117.hd.model.PluginModelRegistry;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class HdApiTest {
	/**
	 * Adds test-only behavior: "throw" makes any command throw, "later" leaves ping's result pending until the test
	 * completes it, and pingIsAsync makes ping count as asynchronous.
	 */
	public static class TestHdApi extends HdApi {
		final List<CompletableFuture<Map<String, Object>>> pending = new CopyOnWriteArrayList<>();
		boolean pingIsAsync;

		@Override
		boolean isAsync(Command command) {
			return command == Command.ping ? pingIsAsync : super.isAsync(command);
		}

		@Override
		CompletableFuture<Map<String, Object>> execute(String sender, Command command, Map<String, Object> data) {
			if (data.containsKey("throw"))
				throw new IllegalStateException("thrown on purpose");
			if (command == Command.ping && data.containsKey("later")) {
				var future = new CompletableFuture<Map<String, Object>>();
				pending.add(future);
				return future;
			}
			return super.execute(sender, command, data);
		}
	}

	/**
	 * Records what 117 HD sends to other plugins, and its subscription changes.
	 */
	public static class Inbox {
		final List<PluginMessage> messages = new CopyOnWriteArrayList<>();
		final List<HdApi.HdSubscriptionChanged> subscriptionChanges = new CopyOnWriteArrayList<>();
		final List<HdApi.HdEvent> events = new CopyOnWriteArrayList<>();

		@Subscribe
		public void onPluginMessage(PluginMessage message) {
			if (message.getNamespace().startsWith(HdApi.NAMESPACE + ":" + HdApi.SELF + ":"))
				messages.add(message);
		}

		@Subscribe
		public void onHdSubscriptionChanged(HdApi.HdSubscriptionChanged event) {
			subscriptionChanges.add(event);
		}

		@Subscribe
		public void onHdEvent(HdApi.HdEvent event) {
			events.add(event);
		}

		PluginMessage only() {
			assertEquals("Expected exactly one message, got " + messages, 1, messages.size());
			return messages.get(0);
		}
	}

	private final List<Throwable> busErrors = new CopyOnWriteArrayList<>();
	private EventBus eventBus;
	private TestHdApi api;
	private PluginModelRegistry registry;
	private Inbox inbox;

	@Before
	public void setUp() {
		eventBus = new EventBus(busErrors::add);
		var injector = Guice.createInjector(binder -> binder.bind(EventBus.class).toInstance(eventBus));
		api = injector.getInstance(TestHdApi.class);
		registry = injector.getInstance(PluginModelRegistry.class);
		inbox = new Inbox();
		eventBus.register(inbox);
		api.startUp();
		inbox.messages.clear();
	}

	@After
	public void tearDown() {
		api.shutDown();
		assertTrue("The EventBus swallowed exceptions: " + busErrors, busErrors.isEmpty());
	}

	private void post(String namespace, String name) {
		post(namespace, name, Map.of());
	}

	private void post(String namespace, String name, Map<String, Object> data) {
		eventBus.post(new PluginMessage(namespace, name, data));
	}

	private static String from(String sender) {
		return HdApi.NAMESPACE + ":" + sender;
	}

	private static String to(String target) {
		return HdApi.NAMESPACE + ":" + HdApi.SELF + ":" + target;
	}

	private static Model model() {
		Model model = mock(Model.class);
		when(model.getVertexNormalsX()).thenReturn(new int[0]);
		return model;
	}

	@Test
	public void startupAndShutdownAreSentToEveryone() {
		api.shutDown();
		api.startUp();
		assertEquals(2, inbox.messages.size());
		assertEquals(to("*"), inbox.messages.get(0).getNamespace());
		assertEquals("event:shutdown", inbox.messages.get(0).getName());
		assertEquals(to("*"), inbox.messages.get(1).getNamespace());
		assertEquals("event:startup", inbox.messages.get(1).getName());
	}

	@Test
	public void synchronousCommandIsAnsweredBeforePostReturns() {
		post(from("a"), "command:ping:1");
		var reply = inbox.only();
		assertEquals(to("a"), reply.getNamespace());
		assertEquals("result:ping:1", reply.getName());
	}

	@Test
	public void messageIdMayContainColons() {
		post(from("a"), "command:ping:x:y");
		assertEquals("result:ping:x:y", inbox.only().getName());
	}

	@Test
	public void synchronousResultNeedsNoMessageId() {
		post(from("a"), "command:ping");
		assertEquals("result:ping", inbox.only().getName());
	}

	@Test
	public void commandsWithoutResultAreOnlyAnsweredOnFailure() {
		post(from("a"), "command:setObjectId:1", Map.of("models", new Model[0], "objectId", 1));
		post(from("a"), "command:reset:2");
		assertTrue(inbox.messages.isEmpty());
	}

	@Test
	public void asynchronousCommandWithResultNeedsMessageId() {
		api.pingIsAsync = true;
		post(from("a"), "command:ping", Map.of("later", true));
		assertEquals("error:protocol", inbox.only().getName());
		assertTrue("The command shouldn't have run", api.pending.isEmpty());

		inbox.messages.clear();
		post(from("a") + ":*", "command:ping");
		assertTrue(inbox.messages.isEmpty());

		post(from("a"), "command:ping:1", Map.of("later", true));
		assertTrue(inbox.messages.isEmpty());
		api.pending.get(0).complete(Map.of());
		assertEquals("result:ping:1", inbox.only().getName());
	}

	@Test
	public void asynchronousCommandIsAnsweredWhenItCompletes() {
		post(from("a"), "command:ping:1", Map.of("later", true));
		assertTrue(inbox.messages.isEmpty());
		assertEquals(1, api.pending.size());

		api.pending.get(0).complete(Map.of("value", 42));
		var reply = inbox.only();
		assertEquals(to("a"), reply.getNamespace());
		assertEquals("result:ping:1", reply.getName());
		assertEquals(42, reply.getData().get("value"));
	}

	@Test
	public void asynchronousCommandsAreAnsweredSeparately() {
		post(from("a"), "command:ping:1", Map.of("later", true));
		post(from("b"), "command:ping:2", Map.of("later", true));
		api.pending.get(1).complete(Map.of());
		api.pending.get(0).complete(Map.of());
		assertEquals(2, inbox.messages.size());
		assertEquals(to("b"), inbox.messages.get(0).getNamespace());
		assertEquals("result:ping:2", inbox.messages.get(0).getName());
		assertEquals(to("a"), inbox.messages.get(1).getNamespace());
		assertEquals("result:ping:1", inbox.messages.get(1).getName());
	}

	@Test
	public void asynchronousCommandCompletedOnAnotherThreadIsAnswered() throws InterruptedException {
		post(from("a"), "command:ping:1", Map.of("later", true));
		var thread = new Thread(() -> api.pending.get(0).complete(Map.of()));
		thread.start();
		thread.join();
		assertEquals("result:ping:1", inbox.only().getName());
	}

	@Test
	public void asynchronousFailureIsAnsweredWithAnException() {
		post(from("a"), "command:ping:1", Map.of("later", true));
		api.pending.get(0).completeExceptionally(new IllegalStateException("failed later"));
		var reply = inbox.only();
		assertEquals("error:exception:1", reply.getName());
		assertTrue(((String) reply.getData().get("message")).contains("failed later"));
	}

	@Test
	public void throwingCommandIsAnsweredWithAnExceptionEvenWithoutMessageId() {
		post(from("a"), "command:setObjectId", Map.of("models", new Model[0], "objectId", 1, "throw", true));
		var reply = inbox.only();
		assertEquals(to("a"), reply.getNamespace());
		assertEquals("error:exception", reply.getName());
		assertTrue(((String) reply.getData().get("message")).contains("thrown on purpose"));
	}

	@Test
	public void malformedMessagesAreAnsweredWithProtocolErrors() {
		String[] names = { "", "command", "command:", "nonsense:ping", "command:nonsense", "subscribe:nonsense", "event:nonsense", "result:ping" };
		for (String name : names) {
			inbox.messages.clear();
			post(from("a"), name);
			var reply = inbox.only();
			assertEquals(name, to("a"), reply.getNamespace());
			assertTrue(name, reply.getName().startsWith("error:protocol"));
			assertNotNull(name, reply.getData().get("message"));
		}
	}

	@Test
	public void errorKeepsTheMessageId() {
		post(from("a"), "command:nonsense:7");
		assertEquals("error:protocol:7", inbox.only().getName());
	}

	@Test
	public void missingSenderIsReportedToEveryone() {
		post(HdApi.NAMESPACE + ":", "command:ping");
		var reply = inbox.only();
		assertEquals(to("*"), reply.getNamespace());
		assertEquals("error:protocol", reply.getName());
	}

	@Test
	public void messagesToEveryoneAreHandledButNeverAnsweredWithErrors() {
		post(from("a") + ":*", "command:ping:1");
		assertEquals("result:ping:1", inbox.only().getName());

		inbox.messages.clear();
		for (String name : new String[] { "", "nonsense:ping", "command:nonsense", "subscribe:nonsense", "event:nonsense", "result:ping" })
			post(from("a") + ":*", name);
		post(HdApi.NAMESPACE + "::*", "command:ping");
		assertTrue(inbox.messages.toString(), inbox.messages.isEmpty());
	}

	@Test
	public void messagesForOthersAndOwnMessagesAreIgnored() {
		post(from("a") + ":b", "command:ping:1");
		post(from("a") + ":117hd:extra", "command:ping:1");
		post("117hd:v2.0:a", "command:ping:1");
		post("other", "command:ping:1");
		assertTrue(inbox.messages.isEmpty());

		// Looks like 117 HD's own message, so the inbox records it, but it isn't answered
		post(to("a"), "command:ping:1");
		assertEquals("command:ping:1", inbox.only().getName());

		inbox.messages.clear();

		post(from("a") + ":117hd", "command:ping:1");
		assertEquals("result:ping:1", inbox.only().getName());
	}

	@Test
	public void pluginsCanMessageEachOtherThroughTheApiNamespace() {
		List<PluginMessage> received = new CopyOnWriteArrayList<>();
		var subscriber = eventBus.register(PluginMessage.class, message -> {
			if (message.getNamespace().equals(from("a") + ":b") || message.getNamespace().equals(from("a") + ":*"))
				received.add(message);
		}, 0);
		post(from("a") + ":b", "event:hello", Map.of("value", 1));
		post(from("a") + ":c", "event:hello");
		post(from("a") + ":*", "event:hello");
		eventBus.unregister(subscriber);

		assertEquals(2, received.size());
		assertEquals(1, received.get(0).getData().get("value"));
		assertTrue(inbox.messages.isEmpty());
	}

	@Test
	public void subscriptionsAreTrackedPerSender() {
		post(from("a"), "subscribe:startup");
		post(from("a"), "subscribe:startup");
		post(from("b"), "subscribe:startup");
		assertTrue(api.hasSubscriberFor(HdApi.Event.startup));
		assertFalse(api.hasSubscriberFor(HdApi.Event.shutdown));

		api.sendEvent(HdApi.Event.startup, Map.of("value", 1));
		assertEquals(2, inbox.messages.size());
		for (var message : inbox.messages) {
			assertEquals("event:startup", message.getName());
			assertEquals(1, message.getData().get("value"));
		}
		assertTrue(inbox.messages.stream().anyMatch(m -> m.getNamespace().equals(to("a"))));
		assertTrue(inbox.messages.stream().anyMatch(m -> m.getNamespace().equals(to("b"))));

		post(from("a"), "unsubscribe:startup");
		assertTrue(api.hasSubscriberFor(HdApi.Event.startup));
		inbox.messages.clear();
		api.sendEvent(HdApi.Event.startup, Map.of());
		assertEquals(to("b"), inbox.only().getNamespace());

		post(from("b"), "unsubscribe:startup");
		post(from("b"), "unsubscribe:startup");
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
	}

	@Test
	public void subscriptionChangesArePostedOnlyForRealChanges() {
		post(from("a"), "subscribe:startup");
		post(from("a"), "subscribe:startup");
		post(from("b"), "subscribe:startup");
		post(from("a"), "unsubscribe:startup");
		post(from("b"), "unsubscribe:startup");
		post(from("b"), "unsubscribe:startup");
		List<Set<String>> expected = List.of(Set.of("a"), Set.of("a", "b"), Set.of("b"), Set.of());
		assertEquals(expected.size(), inbox.subscriptionChanges.size());
		for (int i = 0; i < expected.size(); i++) {
			assertSame(HdApi.Event.startup, inbox.subscriptionChanges.get(i).event);
			assertEquals(expected.get(i), inbox.subscriptionChanges.get(i).subscribers);
		}
	}

	@Test
	public void eventsFromOtherPluginsArePostedInternally() {
		post(from("a"), "event:startup", Map.of("value", 1));
		post(from("b") + ":*", "event:shutdown");
		assertTrue(inbox.messages.isEmpty());
		assertEquals(2, inbox.events.size());
		assertEquals("a", inbox.events.get(0).senderId);
		assertSame(HdApi.Event.startup, inbox.events.get(0).event);
		assertEquals(1, inbox.events.get(0).data.get("value"));
		assertEquals("b", inbox.events.get(1).senderId);
		assertSame(HdApi.Event.shutdown, inbox.events.get(1).event);

		post(from("a"), "event:nonsense");
		assertEquals("error:protocol", inbox.only().getName());
		assertEquals(2, inbox.events.size());
	}

	@Test
	public void setObjectIdAssignsAndClears() {
		Model a = model();
		Model b = model();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a, b, null }, "objectId", 123));
		assertTrue(inbox.messages.isEmpty());
		assertEquals(123, registry.getObjectId(a));
		assertEquals(123, registry.getObjectId(b));
		assertEquals(-1, registry.getObjectId(model()));

		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", -1));
		assertEquals(-1, registry.getObjectId(a));
		assertEquals(123, registry.getObjectId(b));
	}

	@Test
	public void setObjectIdRejectsBadArguments() {
		List<Map<String, Object>> cases = List.of(
			Map.of(),
			Map.of("models", new Model[0]),
			Map.of("objectId", 1),
			Map.of("models", model(), "objectId", 1),
			Map.of("models", new Model[0], "objectId", "1"),
			Map.of("models", new Model[0], "objectId", 1, "uvModel", new Model[0])
		);
		for (var data : cases) {
			inbox.messages.clear();
			post(from("a"), "command:setObjectId:1", data);
			var reply = inbox.only();
			assertEquals(data.toString(), "error:protocol:1", reply.getName());
			assertTrue(((String) reply.getData().get("message")).startsWith("setObjectId: "));
		}
	}

	@Test
	public void sendersCanOnlyClearTheirOwnModels() {
		Model a = model();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 1));
		post(from("b"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", -1));
		assertEquals(1, registry.getObjectId(a));

		// The last assignment wins, and is then the new owner's to clear
		post(from("b"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 2));
		assertEquals(2, registry.getObjectId(a));
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", -1));
		assertEquals(2, registry.getObjectId(a));
		post(from("b"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", -1));
		assertEquals(-1, registry.getObjectId(a));
	}

	@Test
	public void uvModelIsOnlyUsedWhenItMatches() {
		Model posed = model();
		Model rest = model();
		Model other = model();
		when(posed.getVerticesCount()).thenReturn(3);
		when(posed.getFaceCount()).thenReturn(1);
		when(rest.getVerticesCount()).thenReturn(3);
		when(rest.getFaceCount()).thenReturn(1);
		when(other.getVerticesCount()).thenReturn(4);
		when(other.getFaceCount()).thenReturn(2);
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { posed, other }, "objectId", 1, "uvModel", rest));
		assertSame(rest, registry.getUvModel(posed));
		assertSame(other, registry.getUvModel(other));
		Model unregistered = model();
		assertSame(unregistered, registry.getUvModel(unregistered));
	}

	@Test
	public void smoothNormalsAreWorkedOutForModelsWithoutNormals() {
		Model model = mock(Model.class);
		when(model.getVerticesCount()).thenReturn(3);
		when(model.getFaceCount()).thenReturn(1);
		when(model.getVerticesX()).thenReturn(new float[] { 0, 0, 128 });
		when(model.getVerticesY()).thenReturn(new float[] { 0, 0, 0 });
		when(model.getVerticesZ()).thenReturn(new float[] { 0, 128, 0 });
		when(model.getFaceIndices1()).thenReturn(new int[] { 0 });
		when(model.getFaceIndices2()).thenReturn(new int[] { 1 });
		when(model.getFaceIndices3()).thenReturn(new int[] { 2 });
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { model }, "objectId", 1));

		int[][] normals = registry.getNormals(model);
		assertNotNull(normals);
		assertArrayEquals(new int[] { 0, 0, 0 }, normals[0]);
		assertArrayEquals(new int[] { 2048, 2048, 2048 }, normals[1]);
		assertArrayEquals(new int[] { 0, 0, 0 }, normals[2]);

		Model withNormals = model();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { withNormals }, "objectId", 1));
		assertNull(registry.getNormals(withNormals));
	}

	@Test
	public void resetClearsOnlyTheSendersState() {
		Model a = model();
		Model b = model();
		post(from("a"), "subscribe:startup");
		post(from("b"), "subscribe:shutdown");
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 1));
		post(from("b"), "command:setObjectId", Map.of("models", new Model[] { b }, "objectId", 2));

		post(from("a"), "command:reset");
		assertTrue(inbox.messages.isEmpty());
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
		assertTrue(api.hasSubscriberFor(HdApi.Event.shutdown));
		assertEquals(-1, registry.getObjectId(a));
		assertEquals(2, registry.getObjectId(b));
	}

	@Test
	public void modelsAPluginNeverClearsCanStillBeCollected() throws InterruptedException {
		var forgotten = new WeakReference<>(registerUnreferencedModel());
		for (int i = 0; i < 50 && forgotten.get() != null; i++) {
			System.gc();
			Thread.sleep(10);
		}
		assertNull("The registry kept a model alive which its plugin forgot to clear", forgotten.get());
	}

	private Model registerUnreferencedModel() {
		// Mockito keeps the last mock it was called on, so these are plain proxies
		Model model = plainModel();
		Model rest = plainModel();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { model }, "objectId", 1, "uvModel", rest));
		assertEquals(1, registry.getObjectId(model));
		return model;
	}

	/**
	 * A model whose methods return zero, false or null, made without Mockito.
	 */
	static Model plainModel() {
		return (Model) Proxy.newProxyInstance(Model.class.getClassLoader(), new Class<?>[] { Model.class }, (proxy, method, args) -> {
			switch (method.getName()) {
				case "equals":
					return proxy == args[0];
				case "hashCode":
					return System.identityHashCode(proxy);
				case "toString":
					return "Model@" + Integer.toHexString(System.identityHashCode(proxy));
			}
			Class<?> type = method.getReturnType();
			if (type == boolean.class)
				return false;
			if (type.isPrimitive() && type != void.class)
				return Array.get(Array.newInstance(type, 1), 0);
			return null;
		});
	}

	@Test
	public void stateLeftByAMessageHandledDuringShutdownIsClearedOnStart() {
		Model a = model();
		api.shutDown();
		// As if another thread was still handling these when 117 HD shut down
		api.onPluginMessage(new PluginMessage(from("a"), "subscribe:startup", Map.of()));
		api.onPluginMessage(new PluginMessage(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 1)));
		assertTrue(api.hasSubscriberFor(HdApi.Event.startup));

		api.startUp();
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
		assertEquals(-1, registry.getObjectId(a));
	}

	@Test
	public void shutDownClearsEverythingAndStopsListening() {
		Model a = model();
		post(from("a"), "subscribe:startup");
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 1));

		api.shutDown();
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
		assertEquals(-1, registry.getObjectId(a));

		inbox.messages.clear();
		post(from("a"), "command:ping:1");
		assertTrue(inbox.messages.isEmpty());
		api.startUp();
	}
}
