package ru.itmo.nerc.vcb.bot.chat.task.service;

import java.sql.Connection;
import java.sql.SQLException;

import org.telegram.telegrambots.meta.api.objects.message.Message;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import ru.itmo.nerc.vcb.bot.chat.task.TaskContext;
import ru.itmo.nerc.vcb.bot.chat.task.TaskStatusChange;
import ru.itmo.nerc.vcb.bot.user.UserContext;
import ru.itmo.nerc.vcb.db.DatabaseService;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public class TaskStatusChangeService {

    private static volatile TaskStatusChangeService instance;

    public static TaskStatusChangeService getInstance() {
        if (instance == null) {
            synchronized (TaskStatusChangeService.class) {
                if (instance == null) {
                    instance = new TaskStatusChangeService();
                }
            }
        }

        return instance;
    }

    public boolean record(TaskContext task, String content, Message message, UserContext user, String answerRef) throws SQLException {
        try (final var connection = DatabaseService.getInstance().openConnection()) {
            return record(connection, task.getId(), content, user.getUserId(), user.getGroup(), message == null ? null : message.getChatId(), message == null ? null : message.getMessageId(), answerRef);
        }
    }

    public boolean recordBound(TaskContext task, String content, Message message, UserContext user, String reference, java.util.List<String> halls) throws SQLException {
        try (var connection = DatabaseService.getInstance().openConnection()) {
            connection.setAutoCommit(false);
            boolean changed = false;
            for (var hall : halls) {
                changed |= record(connection, task.getId(), content, user.getUserId(), hall, message.getChatId(), message.getMessageId(), reference + ":" + hall, true);
            }
            connection.commit();
            return changed;
        }
    }

    static boolean record(Connection connection, long taskId, String content, long userId, String group, Long chatId, Integer messageId, String answerRef) throws SQLException {
        return record(connection, taskId, content, userId, group, chatId, messageId, answerRef, false);
    }

    static boolean record(Connection connection, long taskId, String content, long userId, String group, Long chatId, Integer messageId, String answerRef, boolean bound) throws SQLException {
        // Use the committed roster and participant in the same statement as the answer.
        // An inline preview has no Telegram message and may mark an untouched group once.
        try (final var insert = connection.prepareStatement("""
                INSERT INTO task_status_change (task_id, subscription_group, content, author_id, change_date, chat_id, message_id, answer_ref)
                SELECT t.id, ?, ?, u.id, ?, ?, ?, ?
                FROM task t JOIN user u ON u.id = ?
                WHERE t.id = ? AND t.state IN ('ENABLED','CREATED')
                  AND u.role IN ('PARTICIPANT','MODERATOR','DEVELOPER') AND (? OR u.subscription_group = ?)
                  AND ((t.type <> 'check' AND t.chat_id <> 0) OR instr(',' || t.groups || ',', ',' || ? || ',') > 0)
                  AND (? IS NOT NULL OR NOT EXISTS (
                      SELECT 1 FROM task_status_change WHERE task_id = t.id AND subscription_group = u.subscription_group
                        AND length(trim(content)) > 0
                  ))
                ON CONFLICT(task_id, answer_ref) DO NOTHING
                """)) {
            int i = 1;
            insert.setString(i++, group);
            insert.setString(i++, content);
            insert.setLong(i++, System.currentTimeMillis());
            insert.setObject(i++, chatId);
            insert.setObject(i++, messageId);
            insert.setString(i++, answerRef);
            insert.setLong(i++, userId);
            insert.setLong(i++, taskId);
            insert.setBoolean(i++, bound);
            insert.setString(i++, group);
            insert.setString(i++, group);
            insert.setString(i++, answerRef);
            return insert.executeUpdate() == 1;
        }
    }

    public TaskStatusChange findMostRecent(long taskId, String group) {
        return DatabaseService.getInstance().mapWrappedOrNull(connection -> {
            try (
                 final var selectStatement = connection.prepareStatement(
                         "SELECT * FROM task_status_change WHERE task_id = ? AND subscription_group = ? AND length(trim(content)) > 0 ORDER BY id DESC LIMIT 1"
                 );
            ) {
                int i = 1;
                selectStatement.setLong(i++, taskId);
                selectStatement.setString(i++, group);

                try (final var queryResult = selectStatement.executeQuery()) {
                    if (queryResult.next()) {
                        return new TaskStatusChange(queryResult);
                    } else {
                        return null;
                    }
                }
            }
        });
    }

}
