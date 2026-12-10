package ru.itmo.nerc.vcb.bot.tracker;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import org.telegram.telegrambots.meta.generics.TelegramClient;
import ru.itmo.nerc.vcb.bot.chat.PrivateScreens;

/** One local tracker supplies the card. Only the Shemplo process owns the Telegram client. */
public final class TrackerBridge implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_REQUEST_BYTES = 64 * 1024;
    private final HttpServer server;
    private final byte[] authorization;
    private final TelegramClient telegram;
    private final TrackerUpdates updates;

    private final HallDispatch halls;

    public static TrackerBridge fromEnvironment(TelegramClient client, HallDispatch halls) throws IOException {
        final var port = System.getenv("SHEMPLO_BRIDGE_PORT");
        final var base = System.getenv("TRACKER_BASE_URL");
        final var secret = System.getenv("SHEMPLO_BRIDGE_SECRET");
        if (port == null && base == null && secret == null) {
            return null;
        }
        if (port == null || base == null || secret == null || !secret.matches("[!-~]{32,}")) {
            throw new IllegalArgumentException("Set SHEMPLO_BRIDGE_PORT, TRACKER_BASE_URL and SHEMPLO_BRIDGE_SECRET (32+ printable ASCII characters) together");
        }
        final int listenPort = Integer.parseInt(port);
        if (listenPort < 1 || listenPort > 65535) {
            throw new IllegalArgumentException("Invalid SHEMPLO_BRIDGE_PORT");
        }
        final var endpoint = trackerEndpoint(base);
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", listenPort), 16);
        return new TrackerBridge(client, server, endpoint, secret, halls);
    }

    static URI trackerEndpoint(String base) {
        final var uri = URI.create(base);
        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() < 1 || uri.getPort() > 65535 || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))) {
            throw new IllegalArgumentException("TRACKER_BASE_URL must be http://127.0.0.1:<port>");
        }
        return uri.resolve("/internal/shemplo/update");
    }

    TrackerBridge(TelegramClient client, HttpServer server, URI tracker, String secret) {
        this(client, server, tracker, secret, null);
    }

    TrackerBridge(TelegramClient client, HttpServer server, URI tracker, String secret, HallDispatch halls) {
        this.halls = halls;
        telegram = client;
        final var bearer = "Bearer " + secret;
        authorization = bearer.getBytes(StandardCharsets.UTF_8);
        updates = new TrackerUpdates(tracker, bearer, client);
        this.server = server;
        server.createContext("/", this::handle);
        server.start();
    }

    /** Own tracker commands even while disabled, since delivered buttons and invite links can outlive a restart. */
    public static boolean consume(Update update, TelegramClient client, TrackerBridge bridge) throws TelegramApiException {
        final var event = TrackerUpdates.event(update);
        if (event != null && bridge != null) {
            if (!update.hasCallbackQuery()) {
                new PrivateScreens(client).prepareTrackerCommand(update.getMessage().getChatId(), update.getUpdateId());
            } else {
                var message = update.getCallbackQuery().getMessage();
                new PrivateScreens(client).prepareTrackerCallback(message.getChatId(), update.getUpdateId(), message.getMessageId());
            }
            bridge.updates.submit(update, event);
            return true;
        }

        final var callback = update.getCallbackQuery();
        if (callback != null && callback.getData() != null && callback.getData().startsWith("tr:")) {
            final var text = event == null ? "Откройте назначение в личном чате с ботом." : "Связь с трекером отключена. Обратитесь к менеджеру.";
            client.executeAsync(AnswerCallbackQuery.builder().callbackQueryId(callback.getId()).text(text).showAlert(true).build());
            return true;
        }
        if (event != null) {
            client.executeAsync(SendMessage.builder().chatId(update.getMessage().getChatId()).text("Личные назначения сейчас отключены. Обратитесь к менеджеру.").build());
            return true;
        }
        return false;
    }

    public static boolean consumeNewTask(Update update, TelegramClient client, TrackerBridge bridge, String description) throws TelegramApiException {
        return forwardInput(update, client, bridge, "/newtask " + description);
    }

    public static boolean consumeTaskText(Update update, TelegramClient client, TrackerBridge bridge, String action, String description) throws TelegramApiException {
        if (!action.matches("ti:(ask|reply|edit):[0-9]+:[0-9]+")) return false;
        return forwardInput(update, client, bridge, "/taskinput " + action + " " + description);
    }

    private static boolean forwardInput(Update update, TelegramClient client, TrackerBridge bridge, String command) throws TelegramApiException {
        final var message = update.getMessage();
        if (message == null || !message.isUserMessage() || message.getFrom() == null || !Boolean.FALSE.equals(message.getFrom().getIsBot()) || !message.getChatId().equals(message.getFrom().getId()))
            return false;
        if (bridge == null) {
            client.executeAsync(SendMessage.builder().chatId(message.getChatId()).text("Трекер отключён. Повторите после подключения.").build());
        } else {
            final var chat = message.getChatId();
            bridge.updates.submit(update, Map.of("update_id", update.getUpdateId(), "message", Map.of(
                    "chat", Map.of("id", chat, "type", "private"), "from", Map.of("id", chat, "is_bot", false), "text", command)));
        }
        return true;
    }

    @Override
    public void close() {
        updates.close();
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            final var provided = exchange.getRequestHeaders().getFirst("Authorization");
            if (provided == null || !MessageDigest.isEqual(authorization, provided.getBytes(StandardCharsets.UTF_8))) {
                respond(exchange, 401, error(401, "Unauthorized"));
                return;
            }
            final var path = exchange.getRequestURI().getRawPath();
            final boolean hallMethod = halls != null && (path.equals("/hallGroups") || path.equals("/hallDispatch"));
            if (!(hallMethod || path.equals("/sendMessage") || path.equals("/editMessageText") || path.equals("/screen"))) {
                respond(exchange, 404, error(404, "Unknown bridge method"));
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                respond(exchange, 405, error(405, "POST required"));
                return;
            }
            final var bytes = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
            if (bytes.length > MAX_REQUEST_BYTES) {
                respond(exchange, 413, error(413, "Card too large"));
                return;
            }
            Object result;
            try {
                var body = JSON.readTree(bytes);
                result = switch (path) {
                    case "/hallGroups" -> halls.groups();
                    case "/hallDispatch" -> halls.enqueue(body);
                    default -> deliver(body, path);
                };
            } catch (HallDispatch.KeyConflict e) {
                respond(exchange, 409, error(409, "Dispatch key already used"));
                return;
            } catch (java.sql.SQLException e) {
                respond(exchange, 503, error(503, "Hall database unavailable"));
                return;
            } catch (IllegalArgumentException | JsonProcessingException e) {
                respond(exchange, 400, error(400, hallMethod ? "Invalid hall dispatch" : "Invalid personal card"));
                return;
            } catch (TelegramApiRequestException e) {
                final var code = e.getErrorCode();
                if (code != null && code >= 400 && code <= 599) {
                    final ObjectNode body = JSON.valueToTree(error(code, e.getApiResponse() == null ? "Telegram rejected the card" : e.getApiResponse()));
                    if (e.getParameters() != null && e.getParameters().getRetryAfter() != null) {
                        body.putObject("parameters").put("retry_after", e.getParameters().getRetryAfter());
                    }
                    respond(exchange, code, body);
                } else {
                    respond(exchange, 502, error(502, "Telegram unavailable"));
                }
                return;
            } catch (TelegramApiException e) {
                respond(exchange, 502, error(502, "Telegram unavailable"));
                return;
            }
            respond(exchange, 200, Map.of("ok", true, "result", result));
        }
    }

    private Object deliver(JsonNode card, String path) throws TelegramApiException, JsonProcessingException {
        if (card == null || !card.path("chat_id").isIntegralNumber() || !card.path("chat_id").canConvertToLong() || card.path("chat_id").longValue() <= 0 || !card.path("text").isTextual() || card.get("text").textValue().isBlank()) {
            throw new IllegalArgumentException("A personal chat and text are required");
        }
        final var chat = card.get("chat_id").longValue();
        final var text = card.get("text").textValue();
        final var keyboard = card.has("reply_markup") ? JSON.treeToValue(card.get("reply_markup"), InlineKeyboardMarkup.class) : null;
        if ("/screen".equals(path)) {
            final var updateId = card.path("update_id");
            if (!updateId.isIntegralNumber() || !updateId.canConvertToLong() || updateId.longValue() < 0)
                throw new IllegalArgumentException("Invalid update id");
            new PrivateScreens(telegram).showTracker(chat, text, keyboard, updateId.longValue(), card.path("hall_description").textValue(), card.path("hall_callback").textValue(), card.path("hall_team_selection").asBoolean());
            return true;
        }
        if ("/sendMessage".equals(path)) {
            final var message = telegram.execute(SendMessage.builder().chatId(chat).text(text).replyMarkup(keyboard).build());
            return Map.of("message_id", message.getMessageId());
        }
        if (!card.path("message_id").isIntegralNumber() || !card.path("message_id").canConvertToInt() || card.path("message_id").intValue() <= 0) {
            throw new IllegalArgumentException("Missing message_id");
        }
        telegram.execute(EditMessageText.builder().chatId(chat).messageId(card.get("message_id").intValue()).text(text).replyMarkup(keyboard).build());
        return true;
    }

    private static Map<String, Object> error(int code, String description) {
        return Map.of("ok", false, "error_code", code, "description", description);
    }

    private static void respond(HttpExchange exchange, int code, Object data) throws IOException {
        final var bytes = JSON.writeValueAsBytes(data);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
