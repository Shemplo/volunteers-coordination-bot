package ru.itmo.nerc.vcb.bot.tracker;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import org.telegram.telegrambots.meta.generics.TelegramClient;
import ru.itmo.nerc.vcb.bot.chat.ChatMetaInformation;
import ru.itmo.nerc.vcb.bot.chat.task.TaskContext;
import ru.itmo.nerc.vcb.bot.chat.task.utils.TaskKeyboardFormer;
import ru.itmo.nerc.vcb.bot.chat.task.utils.TaskUtils;
import ru.itmo.nerc.vcb.cfg.BotEventConfiguration;
import ru.itmo.nerc.vcb.cfg.ConfigurationHolder;
import ru.itmo.nerc.vcb.db.DatabaseService;

/** Publishes native Shemplo tasks with no Telegram source message (chat_id=0). */
@lombok.extern.slf4j.Slf4j
public final class HallDispatch implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final TelegramClient telegram;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("hall-dispatch").factory());

    public HallDispatch(TelegramClient telegram) throws SQLException {
        this.telegram = telegram;
        try (var db = DatabaseService.getInstance().openConnection()) {
            install(db);
        }
        // Recover pending deliveries after a restart. HTTP requests never wait for Telegram.
        worker.scheduleWithFixedDelay(this::drain, 0, 5, TimeUnit.SECONDS);
    }

    static void install(Connection db) throws SQLException {
        try (var s = db.createStatement()) {
            s.execute("""
                    CREATE TABLE IF NOT EXISTS tracker_hall_request (
                        key TEXT PRIMARY KEY, payload TEXT NOT NULL, task_id INTEGER NOT NULL UNIQUE)
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS tracker_hall_delivery (
                        task_id INTEGER NOT NULL, hall TEXT NOT NULL, chat_id INTEGER NOT NULL, message_thread_id INTEGER NOT NULL,
                        state TEXT NOT NULL DEFAULT 'pending', attempts INTEGER NOT NULL DEFAULT 0, next_attempt INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY(task_id, hall, chat_id, message_thread_id))
                    """);
            s.execute("CREATE INDEX IF NOT EXISTS tracker_hall_due ON tracker_hall_delivery(next_attempt,task_id) WHERE state='pending'");
        }
    }

    record Destination(long chat, int thread) {
    }

    record Request(String key, String type, String title, List<String> halls) {
        static Request parse(JsonNode body) {
            if (body == null || !body.isObject()) throw new IllegalArgumentException();
            var key = body.path("key").textValue();
            var type = body.path("type").textValue();
            var title = body.path("title").textValue();
            var halls = body.path("halls");
            if (key == null || !key.matches("[0-9a-f]{64}") || !("task".equals(type) || "question".equals(type) || "check".equals(type)) || title == null || title.isBlank() || title.length() > 1000 || title.indexOf('\0') >= 0 || !halls.isArray() || halls.isEmpty() || halls.size() > 100)
                throw new IllegalArgumentException();
            var sorted = new TreeSet<String>();
            for (var hall : halls) {
                if (!hall.isTextual() || hall.textValue().isBlank() || hall.textValue().contains(",") || !sorted.add(hall.textValue())) {
                    throw new IllegalArgumentException();
                }
            }
            return new Request(key, type, title.strip(), List.copyOf(sorted));
        }

        String payload() {
            return JSON.valueToTree(List.of(type, title, halls)).toString();
        }
    }

    static class KeyConflict extends RuntimeException {
    }

    private static Map<String, Set<Destination>> routes(Connection db, BotEventConfiguration event) throws SQLException {
        Map<String, Set<Destination>> routes = new HashMap<>();
        for (var hall : event.getGroups()) {
            var name = hall.getShortName();
            if (name != null && !name.isBlank() && !name.contains(",")) routes.put(name, new LinkedHashSet<>());
        }
        try (var q = db.prepareStatement("""
                SELECT subscription_group,private_chat_id FROM user WHERE role IN ('PARTICIPANT','MODERATOR','DEVELOPER')
                    AND private_chat_id=id AND private_chat_id>0 AND subscription_group IS NOT NULL
                """); var rows = q.executeQuery()) {
            while (rows.next()) {
                var halls = routes.get(rows.getString(1));
                if (halls != null) halls.add(new Destination(rows.getLong(2), 0));
            }
        }
        try (var q = db.prepareStatement("""
                SELECT chat_id,message_thread_id,value FROM chat_meta_information
                WHERE chat_id<0 AND information_key=? AND length(trim(value))>0
                """)) {
            q.setString(1, Base64.getEncoder().encodeToString(ChatMetaInformation.KEY_DEFAULT_GROUPS.getBytes(StandardCharsets.UTF_8)));
            try (var rows = q.executeQuery()) {
                while (rows.next()) {
                    var dest = new Destination(rows.getLong(1), rows.getInt(2));
                    var groups = Arrays.asList(rows.getString(3).strip().split("\\s*,\\s*"));
                    for (var group : TaskUtils.decideGroups(event, groups).a) {
                        var destinations = routes.get(group);
                        if (destinations != null) destinations.add(dest);
                    }
                }
            }
        }
        return routes;
    }

    Object groups() throws SQLException {
        var event = ConfigurationHolder.getConfigurationFromSingleton().getEvent();
        try (var db = DatabaseService.getInstance().openConnection()) {
            var routes = routes(db, event);
            var halls = new ArrayList<Map<String, String>>();
            for (var group : event.getGroups()) {
                if (!routes.getOrDefault(group.getShortName(), Set.of()).isEmpty()) {
                    halls.add(Map.of("name", group.getShortName(), "label", group.getDisplayName() == null ? group.getShortName() : group.getDisplayName()));
                }
            }
            return Map.of("halls", halls);
        }
    }

    Object enqueue(JsonNode body) throws SQLException {
        var request = Request.parse(body);
        try (var db = DatabaseService.getInstance().openConnection()) {
            long id = enqueue(db, ConfigurationHolder.getConfigurationFromSingleton().getEvent(), request);
            worker.execute(this::drain);
            return Map.of("id", id);
        }
    }

    public long enqueueNative(long author, long screenRevision, ru.itmo.nerc.vcb.bot.chat.HallCompose draft) throws TelegramApiException {
        var type = draft.type();
        var title = draft.title();
        var halls = draft.groups();
        if (author <= 0 || screenRevision < 0 || !List.of("task", "question", "check").contains(type) || title == null || title.isBlank() || title.length() > 1400 || halls.isEmpty())
            throw new IllegalArgumentException("Проверьте описание и выберите залы.");
        var request = new Request("bot:" + author + ":" + screenRevision, type, title.strip(), List.copyOf(new TreeSet<>(halls)));
        try (var db = DatabaseService.getInstance().openConnection()) {
            long id = enqueue(db, ConfigurationHolder.getConfigurationFromSingleton().getEvent(), request, author);
            worker.execute(this::drain);
            return id;
        } catch (SQLException e) {
            throw new TelegramApiException("Cannot queue hall publication", e);
        }
    }

    static long enqueue(Connection db, BotEventConfiguration event, Request request) throws SQLException {
        return enqueue(db, event, request, 0);
    }

    static long enqueue(Connection db, BotEventConfiguration event, Request request, long author) throws SQLException {
        db.setAutoCommit(false);
        try {
            try (var q = db.prepareStatement("SELECT task_id,payload FROM tracker_hall_request WHERE key=?")) {
                q.setString(1, request.key());
                try (var row = q.executeQuery()) {
                    if (row.next()) {
                        if (!request.payload().equals(row.getString(2))) throw new KeyConflict();
                        long id = row.getLong(1);
                        db.commit();
                        return id;
                    }
                }
            }
            var routes = routes(db, event);
            if (author > 0) {
                for (var targets : routes.values()) targets.removeIf(target -> target.chat() > 0);
                var missing = request.halls().stream().filter(h -> routes.getOrDefault(h, Set.of()).isEmpty()).toList();
                if (!missing.isEmpty())
                    throw new IllegalArgumentException("Нет привязанного чата или темы: " + String.join(", ", missing));
            }
            // chat_id=0 cannot be a Telegram chat. Allocate a unique synthetic message number within that namespace.
            long id;
            try (var q = db.prepareStatement("""
                    INSERT INTO task(chat_id,message_thread_id,message_id,author_id,state,task,type,groups)
                    VALUES(0,0,(SELECT coalesce(max(message_id),0)+1 FROM task WHERE chat_id=0),?,'ENABLED',?,?,?) RETURNING id
                    """)) {
                q.setLong(1, author);
                q.setString(2, request.title());
                q.setString(3, request.type());
                q.setString(4, String.join(",", request.halls()));
                try (var row = q.executeQuery()) {
                    row.next();
                    id = row.getLong(1);
                }
            }
            try (var q = db.prepareStatement("INSERT INTO tracker_hall_request(key,payload,task_id) VALUES(?,?,?)")) {
                q.setString(1, request.key());
                q.setString(2, request.payload());
                q.setLong(3, id);
                q.executeUpdate();
            }
            try (var q = db.prepareStatement("INSERT INTO tracker_hall_delivery(task_id,hall,chat_id,message_thread_id) VALUES(?,?,?,?)")) {
                for (String hall : request.halls()) {
                    var targets = routes.get(hall);
                    if (targets == null || targets.isEmpty()) throw new IllegalArgumentException("Unreachable hall");
                    for (var target : targets) {
                        q.setLong(1, id);
                        q.setString(2, hall);
                        q.setLong(3, target.chat());
                        q.setInt(4, target.thread());
                        q.addBatch();
                    }
                }
                q.executeBatch();
            }
            db.commit();
            return id;
        } catch (SQLException | RuntimeException e) {
            db.rollback();
            throw e;
        } finally {
            db.setAutoCommit(true);
        }
    }

    private record Delivery(long task, Destination destination, int attempts) {
    }

    private void drain() {
        try (var db = DatabaseService.getInstance().openConnection()) {
            while (!Thread.currentThread().isInterrupted()) {
                Delivery delivery;
                try (var q = db.prepareStatement("""
                        SELECT task_id,chat_id,message_thread_id,attempts FROM tracker_hall_delivery
                        WHERE state='pending' AND next_attempt<=unixepoch() ORDER BY next_attempt,task_id LIMIT 1
                        """); var row = q.executeQuery()) {
                    if (!row.next()) return;
                    delivery = new Delivery(row.getLong(1), new Destination(row.getLong(2), row.getInt(3)), row.getInt(4));
                }
                deliver(db, delivery);
            }
        } catch (SQLException | RuntimeException e) {
            log.warn("Cannot drain the hall delivery queue", e);
        }
    }

    private void deliver(Connection db, Delivery delivery) throws SQLException {
        var dest = delivery.destination();
        TaskContext task;
        try (var q = db.prepareStatement("SELECT * FROM task WHERE id=?")) {
            q.setLong(1, delivery.task());
            try (var row = q.executeQuery()) {
                if (!row.next()) throw new SQLException("Queued hall task is missing");
                task = new TaskContext(row);
            }
        }
        // Recheck the recipient after queue delays: a volunteer may have moved to another hall.
        var routes = routes(db, ConfigurationHolder.getConfigurationFromSingleton().getEvent());
        var removed = new ArrayList<String>();
        boolean reachable = false;
        try (var q = db.prepareStatement("""
                SELECT hall FROM tracker_hall_delivery WHERE task_id=? AND chat_id=? AND message_thread_id=? AND state='pending'
                """)) {
            q.setLong(1, delivery.task());
            q.setLong(2, dest.chat());
            q.setInt(3, dest.thread());
            try (var rows = q.executeQuery()) {
                while (rows.next()) {
                    String hall = rows.getString(1);
                    if (task.isEnabled() && task.getGroups().contains(hall) && routes.getOrDefault(hall, Set.of()).contains(dest)) {
                        reachable = true;
                    } else {
                        removed.add(hall);
                    }
                }
            }
        }
        if (!removed.isEmpty()) {
            try (var q = db.prepareStatement("""
                    UPDATE tracker_hall_delivery SET state='failed' WHERE task_id=? AND chat_id=? AND message_thread_id=? AND hall=?
                    """)) {
                q.setLong(1, delivery.task());
                q.setLong(2, dest.chat());
                q.setInt(3, dest.thread());
                for (String hall : removed) {
                    q.setString(4, hall);
                    q.addBatch();
                }
                q.executeBatch();
            }
        }
        if (!reachable) return;
        int message;
        try {
            var author = task.getAuthorId() > 0 ? ru.itmo.nerc.vcb.bot.user.UserContextService.getInstance().findContextForExistingUser(task.getAuthorId()) : null;
            var card = SendMessage.builder().chatId(dest.chat()).messageThreadId(dest.thread() == 0 ? null : dest.thread()).text(TaskContext.prepareShortTaskMessage(author, task.getTask(), task.getType()).add("#tasks #tid" + task.getId()).toString()).parseMode("HTML").replyMarkup(TaskKeyboardFormer.makeKeyboard(task, false, List.of(), null)).build();
            message = telegram.execute(card).getMessageId();
        } catch (TelegramApiException e) {
            int delay = Math.min(300, 2 << Math.min(7, delivery.attempts()));
            if (e instanceof TelegramApiRequestException reject && reject.getErrorCode() != null) {
                int code = reject.getErrorCode();
                if (code >= 400 && code < 500 && code != 429 && code != 408) {
                    update(db, delivery, "failed", 0);
                    return;
                }
                if (reject.getParameters() != null && reject.getParameters().getRetryAfter() != null) {
                    delay = Math.max(delay, reject.getParameters().getRetryAfter());
                }
            }
            update(db, delivery, "pending", delay);
            return;
        }
        db.setAutoCommit(false);
        try (var q = db.prepareStatement("""
                INSERT INTO task_status_message(task_id,chat_id,message_thread_id,message_id) VALUES(?,?,?,?)
                ON CONFLICT(task_id,chat_id,message_thread_id) DO UPDATE SET message_id=excluded.message_id
                """)) {
            q.setLong(1, task.getId());
            q.setLong(2, dest.chat());
            q.setInt(3, dest.thread());
            q.setInt(4, message);
            q.executeUpdate();
            update(db, delivery, "sent", 0);
            db.commit();
        } catch (SQLException e) {
            db.rollback();
            throw e;
        } finally {
            db.setAutoCommit(true);
        }
    }

    private static void update(Connection db, Delivery delivery, String state, int delay) throws SQLException {
        try (var q = db.prepareStatement("""
                UPDATE tracker_hall_delivery SET state=?,attempts=attempts+1,next_attempt=unixepoch()+?
                WHERE task_id=? AND chat_id=? AND message_thread_id=? AND state='pending'
                """)) {
            q.setString(1, state);
            q.setInt(2, delay);
            q.setLong(3, delivery.task());
            q.setLong(4, delivery.destination().chat());
            q.setInt(5, delivery.destination().thread());
            q.executeUpdate();
        }
    }

    public void close() {
        worker.shutdownNow();
    }
}
