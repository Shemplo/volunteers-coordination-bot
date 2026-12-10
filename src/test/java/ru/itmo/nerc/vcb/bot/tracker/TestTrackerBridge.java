package ru.itmo.nerc.vcb.bot.tracker;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import ru.itmo.nerc.vcb.bot.chat.HallCompose;
import ru.itmo.nerc.vcb.bot.chat.PrivateScreens;
import ru.itmo.nerc.vcb.cfg.BotEventConfiguration;
import ru.itmo.nerc.vcb.bot.user.UserContextService;
import ru.itmo.nerc.vcb.bot.user.UserRole;
import ru.itmo.nerc.vcb.cfg.ConfigurationHolder;
import ru.itmo.nerc.vcb.db.DatabaseService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import static org.junit.jupiter.api.Assertions.*;

class TestTrackerBridge {
    private String previousConfig;
    private Object previousHolder;
    private Object previousDatabase;

    private static Object singleton(Class<?> type, Object value) throws Exception {
        var field = type.getDeclaredField("instance");
        field.setAccessible(true);
        var previous = field.get(null);
        field.set(null, value);
        return previous;
    }

    @BeforeEach
    void configureDatabase(@TempDir Path temp) throws Exception {
        previousConfig = System.getProperty("bot.configuration.file");
        var config = temp.resolve("event.yml");
        Files.writeString(config, "database:\n  filename: " + temp.resolve("bot.sqlite") + "\n");
        System.setProperty("bot.configuration.file", config.toString());
        previousHolder = singleton(ConfigurationHolder.class, null);
        previousDatabase = singleton(DatabaseService.class, null);
    }

    @AfterEach
    void restoreDatabase() throws Exception {
        singleton(ConfigurationHolder.class, previousHolder);
        singleton(DatabaseService.class, previousDatabase);
        if (previousConfig == null) System.clearProperty("bot.configuration.file");
        else System.setProperty("bot.configuration.file", previousConfig);
    }

    private static final String SECRET = "local-test-only-personal-assignments";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CARD = """
            {"chat_id":52,"text":"Проверить <лоток>","reply_markup":{"inline_keyboard":[[{"text":"В работу","callback_data":"tr:accept:4:1"}]]}}
            """;
    private static final String CALLBACK = """
            {"update_id":4,"callback_query":{"id":"c4","from":{"id":52,"is_bot":false,"first_name":"Demo"},"data":"tr:complete:4:1",
            "message":{"message_id":7,"date":123,"chat":{"type":"private","id":52},"text":"Private description"}}}
            """;

    @ParameterizedTest
    @ValueSource(strings = {"https://127.0.0.1:8080", "http://127.0.0.1:8080/track", "http://127.0.0.1", "http://username@127.0.0.1:8080", "http://other.example:80"})
    void acceptsOnlyExplicitLoopbackTracker(String base) {
        assertThrows(IllegalArgumentException.class, () -> TrackerBridge.trackerEndpoint(base));
    }

    @Test
    void leavesNativeCommandsHallRepliesAndOtherSendersAlone() throws Exception {
        final var routed = JSON.valueToTree(TrackerUpdates.event(JSON.readValue(CALLBACK, Update.class)));
        assertEquals(52, routed.at("/callback_query/from/id").asInt());
        assertFalse(routed.toString().contains("Private description"));
        assertFalse(routed.toString().contains("Demo"));
        for (String event : List.of(CALLBACK.replace("private", "supergroup"), CALLBACK.replaceFirst("52", "53"), CALLBACK.replace("tr:complete:4:1", "native"), CALLBACK.replace("false", "true"))) {
            assertNull(TrackerUpdates.event(JSON.readValue(event, Update.class)));
        }
        final String message = """
                {"update_id":3,"message":{"message_id":1,"chat":{"id":52,"type":"private"},
                "from":{"id":52,"is_bot":false,"first_name":"A"},"text":"%s"}}
                """;
        for (String text : List.of("/start", "/subscribe", "/start native", "Принтер работает")) {
            assertNull(TrackerUpdates.event(JSON.readValue(message.formatted(text), Update.class)));
        }
        for (String text : List.of("/start tr_demo", "/tasks", "/newtask", "/newtask@sample_bot Нужен кабель")) {
            assertNotNull(TrackerUpdates.event(JSON.readValue(message.formatted(text), Update.class)));
        }
    }

    private static TelegramClient telegram(Collection<Object> actions) {
        return (TelegramClient) Proxy.newProxyInstance(TelegramClient.class.getClassLoader(), new Class<?>[]{TelegramClient.class}, (proxy, method, args) -> {
            actions.add(args[0]);
            if ("executeAsync".equals(method.getName())) {
                return CompletableFuture.completedFuture(true);
            }
            assertEquals("execute", method.getName());
            if (args[0] instanceof SendMessage) {
                final var sent = new Message();
                sent.setMessageId(701);
                return sent;
            }
            return true;
        });
    }

    private static HttpResponse<String> post(HttpClient client, URI uri, String path, String secret, String body) throws Exception {
        final var request = HttpRequest.newBuilder(uri.resolve(path)).header("Authorization", "Bearer " + secret).timeout(Duration.ofSeconds(2)).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void relaysOnlyPrivateTextAndKeyboardsThroughAuthenticatedMethods() throws Exception {
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        final var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        final var actions = new LinkedBlockingDeque<Object>();
        try (var bridge = new TrackerBridge(telegram(actions), server, uri, SECRET); var http = HttpClient.newHttpClient()) {
            assertEquals(401, post(http, uri, "/sendMessage", "incorrect", CARD).statusCode());
            assertEquals(404, post(http, uri, "/getUpdates", SECRET, CARD).statusCode());
            assertEquals(400, post(http, uri, "/sendMessage", SECRET, CARD.replace("52", "-52")).statusCode());
            assertTrue(actions.isEmpty());
            final var sent = post(http, uri, "/sendMessage", SECRET, CARD);
            assertEquals(200, sent.statusCode(), sent.body());
            assertEquals(701, JSON.readTree(sent.body()).at("/result/message_id").asInt());
            final var send = (SendMessage) actions.getFirst();
            assertEquals("52", send.getChatId());
            assertNull(send.getParseMode());
            assertEquals("Проверить <лоток>", send.getText());
            final var edit = post(http, uri, "/editMessageText", SECRET, CARD.replace("\"chat_id\"", "\"message_id\":701,\"chat_id\""));
            assertEquals(200, edit.statusCode(), edit.body());
            final var update = (EditMessageText) actions.getLast();
            assertEquals("tr:accept:4:1", update.getReplyMarkup().getKeyboard().getFirst().getFirst().getCallbackData());
        }
    }

    @Test
    void hallTeamOpensCurrentDraftWithFullDescriptionForModerator() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        var actions = new LinkedBlockingDeque<Object>();
        var client = telegram(actions);
        var user = UserContextService.getInstance().findContextForExistingUser(52);
        var event = new BotEventConfiguration();
        event.setGroups(List.of(new BotEventConfiguration.EventGroup("C", "Hall C")));
        ConfigurationHolder.getConfigurationFromSingleton().setEvent(event);
        String callback = "tr:draft:8:1:team:3";
        String description = "Проверить воду в зале. ".repeat(50);
        String card = """
                {"chat_id":52,"text":"Проверить воду…","update_id":41,
                "hall_callback":"%s","hall_team_selection":true,"hall_description":%s,"reply_markup":{"inline_keyboard":[[
                {"text":"Hall","callback_data":"%s"},{"text":"Press","callback_data":"tr:draft:8:1:team:4"}]]}}
                """.formatted(callback, JSON.writeValueAsString(description), callback);
        var screens = new PrivateScreens(client);
        var role = user.getRole();
        try (var bridge = new TrackerBridge(client, server, uri, SECRET); var http = HttpClient.newHttpClient()) {
            user.setRole(UserRole.PARTICIPANT);
            assertEquals(200, post(http, uri, "/screen", SECRET, card).statusCode());
            var participant = (InlineKeyboardMarkup) ((SendMessage) actions.getLast()).getReplyMarkup();
            assertEquals(callback, participant.getKeyboard().getFirst().getFirst().getCallbackData());

            user.setRole(UserRole.MODERATOR);
            assertEquals(200, post(http, uri, "/screen", SECRET, card.replace("41,", "42,")).statusCode());
            var buttons = ((EditMessageText) actions.getLast()).getReplyMarkup().getKeyboard().getFirst();
            assertEquals(callback, ((EditMessageText) actions.getLast()).getReplyMarkup().getKeyboard().getLast().getFirst().getCallbackData());
            String open = buttons.getFirst().getCallbackData();
            assertTrue(open.matches("nav:[0-9]+:create-hall"), open);
            assertEquals("tr:draft:8:1:team:4", buttons.getLast().getCallbackData());

            var tap = JSON.readValue(CALLBACK, Update.class);
            tap.setUpdateId(43);
            tap.getCallbackQuery().setData(open);
            ((Message) tap.getCallbackQuery().getMessage()).setMessageId(701);
            assertTrue(screens.consume(tap, bridge));
            var picker = (EditMessageText) actions.getLast();
            assertTrue(picker.getReplyMarkup().getKeyboard().stream().flatMap(List::stream).anyMatch(b -> b.getText().equals("Hall C")));
            assertEquals(description.strip(), HallCompose.load(52).title().strip());
            tap.setUpdateId(44);
            assertTrue(screens.consume(tap, bridge));
            assertInstanceOf(AnswerCallbackQuery.class, actions.getLast());
        } finally {
            user.setRole(role);
        }
    }

    @Test
    void staleTrackerButtonsAreAcknowledgedEvenAfterTheBridgeIsDisabled() throws Exception {
        final var actions = new LinkedBlockingDeque<Object>();
        final var client = telegram(actions);
        assertTrue(TrackerBridge.consume(JSON.readValue(CALLBACK, Update.class), client, null));
        final var disabled = (AnswerCallbackQuery) actions.getFirst();
        assertTrue(disabled.getShowAlert());
        assertTrue(disabled.getText().contains("отключена"));
        assertTrue(TrackerBridge.consume(JSON.readValue(CALLBACK.replace("private", "supergroup"), Update.class), client, null));
        final var foreign = (AnswerCallbackQuery) actions.getLast();
        assertTrue(foreign.getText().contains("личном чате"));
    }

    @Test
    void blockedTrackerDoesNotHoldNativePollingAndOverflowGetsRetryFeedback() throws Exception {
        final var testTracker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var received = new LinkedBlockingDeque<Integer>();
        testTracker.createContext("/update", exchange -> {
            try (exchange) {
                received.add(JSON.readTree(exchange.getRequestBody()).get("update_id").asInt());
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                final var body = JSON.writeValueAsBytes(java.util.Map.of("text", "Принято"));
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        testTracker.start();
        final var uri = URI.create("http://127.0.0.1:" + testTracker.getAddress().getPort() + "/update");
        final var actions = new LinkedBlockingDeque<Object>();
        final var client = telegram(actions);
        try (var bridge = new TrackerBridge(client, HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8), uri, SECRET)) {
            try {
                assertTrue(TrackerBridge.consume(JSON.readValue(CALLBACK, Update.class), client, bridge));
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                final var nativeReply = JSON.readValue(CALLBACK.replace("tr:complete:4:1", "/answertask id 1; answer ok"), Update.class);
                assertFalse(TrackerBridge.consume(nativeReply, client, bridge));
                assertTrue(actions.isEmpty(), "native dispatch returned while the tracker still held the first callback");
                for (int i = 0; i < TrackerUpdates.MAX_WAITING; ++i) {
                    final var subsequent = JSON.readValue(CALLBACK, Update.class);
                    subsequent.setUpdateId(5 + i);
                    TrackerBridge.consume(subsequent, client, bridge);
                }
                final var overflow = JSON.readValue(CALLBACK.replace("c4", "overflow"), Update.class);
                TrackerBridge.consume(overflow, client, bridge);
                final var feedback = (AnswerCallbackQuery) actions.pollFirst(1, TimeUnit.SECONDS);
                assertNotNull(feedback);
                assertEquals("overflow", feedback.getCallbackQueryId());
                assertTrue(feedback.getShowAlert());
                assertTrue(feedback.getText().contains("ещё раз"));
                assertEquals(List.of(4), List.copyOf(received));
            } finally {
                release.countDown();
            }
            assertEquals(4, received.pollFirst(1, TimeUnit.SECONDS));
            assertEquals(5, received.pollFirst(1, TimeUnit.SECONDS));
        } finally {
            testTracker.stop(0);
        }
    }

    @Test
    void trackerOutageReturnsRetryFeedbackWithoutClaimingCompletion() throws Exception {
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        final var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        // Route back to an unknown endpoint, simulating a tracker that did not acknowledge the update.
        final var actions = new LinkedBlockingDeque<Object>();
        try (var bridge = new TrackerBridge(telegram(actions), server, uri.resolve("/offline"), SECRET)) {
            assertTrue(TrackerBridge.consume(JSON.readValue(CALLBACK, Update.class), telegram(actions), bridge));
            final var answer = (AnswerCallbackQuery) actions.pollFirst(2, TimeUnit.SECONDS);
            assertNotNull(answer);
            assertTrue(answer.getShowAlert());
            assertTrue(answer.getText().contains("ещё раз"));
            assertEquals("c4", answer.getCallbackQueryId());
        }
    }
}
