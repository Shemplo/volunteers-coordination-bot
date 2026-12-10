package ru.itmo.nerc.vcb.bot.tracker;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

@lombok.extern.slf4j.Slf4j
final class TrackerUpdates implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern COMMAND = Pattern.compile("/(?:start(?:@\\w+)?\\s+tr_[A-Za-z0-9_-]+|tasks(?:@\\w+)?|newtask(?:@\\w+)?(?:\\s+[\\s\\S]*)?)");
    static final int MAX_WAITING = 32;
    private static final long RESPONSE_BUDGET = TimeUnit.SECONDS.toNanos(3);
    // Keep /start, accept and complete in polling order. A stalled tracker must not hold up native hall updates.
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(MAX_WAITING), Thread.ofPlatform().daemon().name("tracker-updates").factory());
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).proxy(HttpClient.Builder.NO_PROXY).build();
    private final URI tracker;
    private final String authorization;
    private final TelegramClient telegram;

    TrackerUpdates(URI tracker, String authorization, TelegramClient telegram) {
        this.tracker = tracker;
        this.authorization = authorization;
        this.telegram = telegram;
    }

    /**
     * Forward just the routing, identity and action fields required by the tracker. Native hall commands keep their own
     * handler.
     */
    static Map<String, ?> event(Update update) {
        final var callback = update.getCallbackQuery();
        final var message = callback != null ? callback.getMessage() : update.getMessage();
        if (message == null || !message.isUserMessage()) {
            return null;
        }
        final var action = callback != null ? callback.getData() : update.getMessage().getText();
        if (action == null || (callback != null ? !action.startsWith("tr:") : !action.startsWith("/") || !COMMAND.matcher(action.trim()).matches())) {
            return null;
        }
        final var sender = callback != null ? callback.getFrom() : update.getMessage().getFrom();
        if (sender == null || !Boolean.FALSE.equals(sender.getIsBot()) || !message.getChatId().equals(sender.getId())) {
            return null;
        }
        final var from = Map.of("id", sender.getId(), "is_bot", false);
        final var chat = Map.of("id", message.getChatId(), "type", "private");
        if (callback != null) {
            return Map.of("update_id", update.getUpdateId(), "callback_query", Map.of(
                    "id", callback.getId(), "data", action, "from", from, "message", Map.of("chat", chat, "message_id", message.getMessageId())
            ));
        }
        return Map.of("update_id", update.getUpdateId(), "message", Map.of("chat", chat, "from", from, "text", action.trim()));
    }

    private record Receipt(String callbackId, Long chatId, boolean linking) {
        static Receipt from(Update update) {
            if (update.hasCallbackQuery()) {
                return new Receipt(update.getCallbackQuery().getId(), null, false);
            }
            final var message = update.getMessage();
            return new Receipt(null, message.getChatId(), message.getText().trim().startsWith("/start"));
        }
    }

    void submit(Update update, Map<String, ?> event) {
        final var receipt = Receipt.from(update);
        final var deadline = System.nanoTime() + RESPONSE_BUDGET;
        try {
            worker.execute(() -> feedback(receipt, request(event, deadline)));
        } catch (RejectedExecutionException e) {
            feedback(receipt, null);
        }
    }

    private JsonNode request(Map<String, ?> event, long deadline) {
        final var left = deadline - System.nanoTime();
        if (left <= 0) {
            return null;
        }
        try {
            final var request = HttpRequest.newBuilder(tracker).timeout(Duration.ofNanos(left)).header("Content-Type", "application/json").header("Authorization", authorization).POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(event))).build();
            final var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 200) {
                return JSON.readTree(response.body());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // The tracker may already have committed. Keep the card active so the volunteer can retry.
        }
        return null;
    }

    private void feedback(Receipt receipt, JsonNode answer) {
        try {
            if (receipt.callbackId() != null) {
                final boolean ok = answer != null && answer.path("text").isTextual();
                final var text = ok ? answer.get("text").textValue() : "Трекер не подтвердил действие. Нажмите кнопку ещё раз.";
                telegram.executeAsync(AnswerCallbackQuery.builder().callbackQueryId(receipt.callbackId()).text(text).showAlert(!ok || answer.path("show_alert").asBoolean()).build());
            } else if (answer == null || !answer.path("ok").asBoolean()) {
                final var text = receipt.linking() ? "Трекер не подтвердил подключение. Откройте ссылку менеджера ещё раз." : "Трекер недоступен. Повторите /tasks.";
                telegram.executeAsync(SendMessage.builder().chatId(receipt.chatId()).text(text).build());
            }
        } catch (TelegramApiException e) {
            log.warn("Failed to submit tracker action feedback to Telegram");
        }
    }

    @Override
    public void close() {
        worker.close();
        http.close();
    }
}
