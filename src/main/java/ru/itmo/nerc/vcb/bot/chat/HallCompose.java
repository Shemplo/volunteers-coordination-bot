package ru.itmo.nerc.vcb.bot.chat;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import ru.itmo.nerc.vcb.db.DatabaseService;

/**
 * Draft for the existing Telegram inline publication flow. Hall names use the same CSV representation as native tasks.
 */
public record HallCompose(String title, List<String> groups, long taskId, String originalVersion, String type) {
    public static HallCompose load(long chat) throws TelegramApiException {
        try (var db = DatabaseService.getInstance().openConnection(); var q = db.prepareStatement("SELECT title,selected_groups,task_id,original_version,publication_type FROM hall_compose WHERE chat_id=?")) {
            q.setLong(1, chat);
            try (var row = q.executeQuery()) {
                if (!row.next()) return empty();
                String selected = row.getString(2);
                return new HallCompose(row.getString(1), selected.isEmpty() ? List.of() : List.of(selected.split(",")), row.getLong(3), row.getString(4), row.getString(5));
            }
        } catch (SQLException e) {
            throw new TelegramApiException("Cannot read hall draft", e);
        }
    }

    static HallCompose empty() {
        return new HallCompose("", List.of(), 0, "", "task");
    }

    HallCompose withTitle(String text) {
        return new HallCompose(text, groups, taskId, originalVersion, type);
    }

    static HallCompose editing(ru.itmo.nerc.vcb.bot.chat.task.TaskContext task) {
        String values = task.getTask() + "\u0000" + task.getType() + "\u0000" + String.join(",", task.getGroups()) + "\u0000" + task.getState().name();
        String version = java.util.UUID.nameUUIDFromBytes(values.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        return new HallCompose(task.getTask(), task.getGroups(), task.getId(), version, task.getType());
    }

    HallCompose toggle(String group) {
        List<String> names = new ArrayList<>(groups);
        if (!names.remove(group)) names.add(group);
        return withGroups(names);
    }

    HallCompose withGroups(List<String> selected) {
        return new HallCompose(title, selected, taskId, originalVersion, type);
    }

    HallCompose withType(String type) {
        return new HallCompose(title, groups, taskId, originalVersion, type);
    }

    void save(long chat) throws TelegramApiException {
        try (var db = DatabaseService.getInstance().openConnection(); var q = db.prepareStatement("INSERT OR REPLACE INTO hall_compose(chat_id,title,selected_groups,task_id,original_version,publication_type) VALUES(?,?,?,?,?,?)")) {
            q.setLong(1, chat);
            q.setString(2, title);
            q.setString(3, String.join(",", groups));
            q.setLong(4, taskId);
            q.setString(5, originalVersion);
            q.setString(6, type);
            q.executeUpdate();
        } catch (SQLException e) {
            throw new TelegramApiException("Cannot save hall draft", e);
        }
    }

    /** The inline picker can stay open while its author edits the draft on another device. */
    public String key() {
        return "hall-" + java.util.UUID.nameUUIDFromBytes((title + "\u0000" + String.join(",", groups)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    String query(boolean binding) {
        return binding ? "key default groups; value " + String.join(", ", groups) : key();
    }
}
