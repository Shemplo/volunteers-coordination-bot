package ru.itmo.nerc.vcb.bot.chat.task;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Date;

import lombok.Getter;
import lombok.ToString;

@Getter
@ToString
public class TaskStatusChange {

    private final long id;

    private final long taskId;
    private final String content;
    private final String group;

    private final Long chatId;
    private final Integer messageId;
    private final Date changeDate;
    private final long authorId;

    public TaskStatusChange(ResultSet queryResult) throws SQLException {
        authorId = queryResult.getLong("author_id");
        changeDate = queryResult.getDate("change_date");

        content = queryResult.getString("content");
        group = queryResult.getString("subscription_group");
        id = queryResult.getLong("id");
        taskId = queryResult.getLong("task_id");

        final long chat = queryResult.getLong("chat_id");
        chatId = queryResult.wasNull() ? null : chat;

        final int message = queryResult.getInt("message_id");
        messageId = queryResult.wasNull() ? null : message;
    }

}
