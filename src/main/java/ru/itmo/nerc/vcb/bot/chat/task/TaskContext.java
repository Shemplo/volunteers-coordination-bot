package ru.itmo.nerc.vcb.bot.chat.task;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.StringJoiner;

import org.apache.commons.lang3.function.FailableBiConsumer;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;

import lombok.Getter;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import ru.itmo.nerc.vcb.bot.InlineQueryProcessor.ParsedQuery;
import ru.itmo.nerc.vcb.bot.TelegramBot;
import ru.itmo.nerc.vcb.bot.chat.ChatMetaInformation;
import ru.itmo.nerc.vcb.bot.chat.service.ChatMetaInformationService;
import ru.itmo.nerc.vcb.bot.chat.service.ChatsBroadcaster;
import ru.itmo.nerc.vcb.bot.chat.task.service.TaskStatusChangeService;
import ru.itmo.nerc.vcb.bot.chat.task.utils.TaskKeyboardFormer;
import ru.itmo.nerc.vcb.bot.chat.task.utils.TaskUtils;
import ru.itmo.nerc.vcb.bot.user.UserContext;
import ru.itmo.nerc.vcb.bot.user.UserContextService;
import ru.itmo.nerc.vcb.cfg.BotEventConfiguration;
import ru.itmo.nerc.vcb.cfg.ConfigurationHolder;
import ru.itmo.nerc.vcb.db.DatabaseService;
import ru.itmo.nerc.vcb.db.DateUtils;

@Slf4j
@Getter
@ToString
public class TaskContext {

    public static final String TYPE_CHECK = "check";
    public static final String TYPE_QUESTION = "question";
    public static final String TYPE_TASK = "task";

    public static final String STATE_DONE = "✅ Выполнили";
    public static final String STATE_IN_PROCESS = "💃 В процессе";

    public static final String STATE_CHECK_OK = "✅ OK";
    public static final String STATE_CHECK_FAILED = "❌ Fail";
    public static final String STATE_CHECK_IN_PROCESS = "💃 Wait";

    private final long id;

    // Effectively final
    private volatile long chatId;
    private volatile Integer messageThreadId;
    private volatile int messageId;
    private volatile long authorId;

    // Variable fields
    private volatile TaskState state;
    private volatile String task;
    private volatile String type;
    private volatile Integer priority;
    private volatile List<String> groups = List.of();

    private volatile Long stateEditorId;
    private volatile Date stateChangeDate;

    public TaskContext(UserContext author, Message message, ParsedQuery parsedQuery) {
        chatId = message.getChatId();
        messageThreadId = message.getMessageThreadId();
        messageId = message.getMessageId();
        authorId = author.getUserId();

        task = parsedQuery.getTask();
        type = parsedQuery.getType();
        priority = parsedQuery.parsePriority();
        state = TaskState.CREATED;

        if (parsedQuery.getGroups() == null) {
            final var chatMetaInformationService = ChatMetaInformationService.getInstance();
            final var defaultGroups = chatMetaInformationService.findOrCreateByChatAndKey(chatId, message.getMessageThreadId(), ChatMetaInformation.KEY_DEFAULT_GROUPS);
            if (defaultGroups.getValue() != null) {
                final var defaultGroupsList = Arrays.asList(defaultGroups.getValue().split("\\s*,\\s*"));
                groups = TaskUtils.decideGroups(parsedQuery.getEvent(), defaultGroupsList).a;
            }
        } else {
            groups = parsedQuery.getIncludeGroups();
        }

        id = insertAndGetId(chatId, messageId, authorId, state);

        // This will cause `persist` and `updateMessage` methods to be called
        setState(null, TaskState.ENABLED);
    }

    public TaskContext(ResultSet queryResult) throws SQLException {
        id = queryResult.getLong("id");

        chatId = queryResult.getLong("chat_id");
        final var threadId = queryResult.getInt("message_thread_id");
        messageThreadId = threadId == 0 ? null : threadId;
        messageId = queryResult.getInt("message_id");
        authorId = queryResult.getLong("author_id");

        task = queryResult.getString("task");
        type = queryResult.getString("type");
        priority = (Integer) queryResult.getObject("priority");

        final var stateName = queryResult.getString("state");
        state = TaskState.parseOrDefault(stateName, TaskState.ENABLED);

        final var groupsString = queryResult.getString("groups");
        groups = groupsString == null || groupsString.length() == 0 ? List.of() : Arrays.asList(groupsString.split(","));

        stateEditorId = queryResult.getLong("state_editor_id");
        if (queryResult.wasNull()) {
            stateEditorId = null;
        }

        stateChangeDate = queryResult.getDate("state_change_date");
    }

    private Long insertAndGetId(long chatId, int messageId, long authorId, TaskState state) {
        return DatabaseService.getInstance().mapWrappedOrNull(connection -> {
            try (final var insertStatement = connection.prepareStatement("INSERT INTO task (chat_id, message_id, author_id, state, message_thread_id) VALUES (?, ?, ?, ?, ?)")) {
                int i = 1;
                insertStatement.setLong(i++, chatId);
                insertStatement.setInt(i++, messageId);
                insertStatement.setLong(i++, authorId);
                insertStatement.setString(i++, state.name());
                insertStatement.setInt(i++, messageThreadId == null ? 0 : messageThreadId);
                insertStatement.execute();
            }

            try (final var selectStatement = connection.prepareStatement("SELECT * FROM task WHERE chat_id = ? AND message_id = ?")) {
                int i = 1;
                selectStatement.setLong(i++, chatId);
                selectStatement.setInt(i++, messageId);

                try (final var fetchResult = selectStatement.executeQuery()) {
                    if (fetchResult.next()) {
                        return fetchResult.getLong("id");
                    } else {
                        log.error("Task entry not found!");
                    }
                }
            }

            // Impossible
            return null;
        });
    }

    private void persist() {
        synchronized (this) {
            DatabaseService.getInstance().doWrapped(connection -> {
                try (final var insertStatement = connection.prepareStatement(
                        "UPDATE task SET state = ?, task = ?, type = ?, priority = ?, groups = ?, state_editor_id = ?, state_change_date = ? WHERE id = ?"
                )) {
                    int i = 1;
                    insertStatement.setString(i++, state.name());
                    insertStatement.setString(i++, task);
                    insertStatement.setString(i++, type);
                    insertStatement.setObject(i++, priority, Types.INTEGER);
                    insertStatement.setString(i++, String.join(",", groups));
                    if (stateEditorId == null) {
                        insertStatement.setNull(i++, Types.BIGINT);
                    } else {
                        insertStatement.setLong(i++, stateEditorId);
                    }

                    if (stateChangeDate == null) {
                        insertStatement.setNull(i++, Types.DATE);
                    } else {
                        insertStatement.setDate(i++, new java.sql.Date(stateChangeDate.getTime()));
                    }

                    insertStatement.setLong(i++, id);
                    insertStatement.execute();
                }
            });
        }
    }

    public boolean isCheck() {
        return TYPE_CHECK.equals(type);
    }

    public boolean isQuestion() {
        return TYPE_QUESTION.equals(type);
    }

    public boolean isTask() {
        return TYPE_TASK.equals(type);
    }

    public boolean isEnabled() {
        return state == TaskState.CREATED || state == TaskState.ENABLED;
    }

    /**
     * @return true if task is actually active for PARTICIPANT's
     */
    public boolean isAnswerable() {
        return state != TaskState.FINALIZED;
    }

    public boolean isDisabled() {
        return state == TaskState.DISABLED;
    }

    public boolean isCancelled() {
        return state == TaskState.CANCELLED;
    }

    public boolean isFinalized() {
        return state == TaskState.FINALIZED;
    }

    public TaskContext setState(UserContext editor, TaskState state) {
        if (this.state != state && state != null) {
            this.state = state;

            if (editor != null) {
                stateEditorId = editor.getUserId();
                stateChangeDate = new Date();
            }

            persist();
            updateMessage();
        }

        return this;
    }

    public TaskContext setTask(String task) {
        if (!Objects.equals(this.task, task) && task != null) {
            this.task = task;

            persist();
            updateMessage();
        }

        return this;
    }

    public TaskContext setPriority(Integer priority) {
        if (!Objects.equals(this.priority, priority)) {
            this.priority = priority;

            persist();
            updateMessage();
        }

        return this;
    }

    public TaskContext setType(String type) {
        if (!Objects.equals(this.type, type) && type != null) {
            this.type = type;

            persist();
            updateMessage();
        }

        return this;
    }

    public TaskContext setGroups(List<String> groups) {
        if (!Objects.equals(this.groups, groups) && groups != null) {
            this.groups = List.copyOf(groups);

            persist();
            updateMessage();
        }

        return this;
    }

    //

    public void broadcastTextMessageForGroup(String group, String text) {
        log.info("Sending broadcast text message to `{}` group...:\n{}", group, text);
        final var taskUpdatesBroadcast = ChatsBroadcaster.getInstance();
        final var userContextService = UserContextService.getInstance();

        for (final var member : userContextService.findGroupMembers(group)) {
            if (member.getUserId() == authorId) {
                continue;
            }

            log.info("Broadcast message to @{}...", member.getUsername());
            taskUpdatesBroadcast.sendBroadcastMessage(this, member.getPrivateChatId(), text, null);
        }

        for (final var destination : findGroupChats(group)) {
            taskUpdatesBroadcast.sendMessage(destination.getChatId(), destination.getMessageThreadId(), text, null, message -> {
            });
        }
    }

    public void broadcastTaskForGroup(String group, TaskContext task) {
        log.info("Sending broadcast message to `{}` group...", group);

        try {
            final var taskUpdatesBroadcast = ChatsBroadcaster.getInstance();
            final var userContextService = UserContextService.getInstance();

            prepareGroupMessage(group, (text, keyboard) -> {
                for (final var member : userContextService.findGroupMembers(group)) {
                    if (member.getUserId() == authorId) {
                        continue;
                    }

                    log.info("Broadcast message to @{}...", member.getUsername());
                    taskUpdatesBroadcast.sendBroadcastMessage(this, member.getPrivateChatId(), text, keyboard);
                }
                for (final var destination : findGroupChats(group)) {
                    taskUpdatesBroadcast.sendBroadcastMessage(this, destination.getChatId(), destination.getMessageThreadId(), text, keyboard);
                }
            });
        } catch (TelegramApiException tapie) {
            log.error("Failed to send message", tapie);
        }
    }

    public void broadcastTaskUpdateForGroup(String group, boolean taskEdited) {
        log.info("Sending broadcast message update to `{}` group...", group);

        try {
            final var taskUpdatesBroadcast = ChatsBroadcaster.getInstance();
            final var userContextService = UserContextService.getInstance();

            prepareGroupMessage(group, (text, keyboard) -> {
                for (final var member : userContextService.findGroupMembers(group)) {
                    if (member.getUserId() == authorId) {
                        continue;
                    }

                    log.info("Broadcast update to @{}...", member.getUsername());
                    taskUpdatesBroadcast.sendBroadcastUpdate(this, taskEdited, member.getPrivateChatId(), text, keyboard);
                }
                for (final var destination : findGroupChats(group)) {
                    taskUpdatesBroadcast.sendBroadcastUpdate(this, taskEdited, destination.getChatId(), destination.getMessageThreadId(), text, keyboard);
                }
            });
        } catch (TelegramApiException tapie) {
            log.error("Failed to send message", tapie);
        }
    }

    private List<ChatMetaInformation> findGroupChats(String group) {
        final var event = ConfigurationHolder.getConfigurationFromSingleton().getEvent();
        final var bindings = ChatMetaInformationService.getInstance().findByKey(ChatMetaInformation.KEY_DEFAULT_GROUPS);
        return bindings.stream().filter(binding -> binding.getChatId() != chatId || !Objects.equals(binding.getMessageThreadId(), messageThreadId)).filter(binding -> binding.getValue() != null).filter(binding -> TaskUtils.decideGroups(event, Arrays.asList(binding.getValue().split("\\s*,\\s*"))).a.contains(group)).toList();
    }

    private void prepareGroupMessage(String group, FailableBiConsumer<String, InlineKeyboardMarkup, TelegramApiException> doOnReady) throws TelegramApiException {
        final var userContextService = UserContextService.getInstance();

        final var event = ConfigurationHolder.getConfigurationFromSingleton().getEvent();
        final var author = userContextService.findContextForExistingUser(authorId);

        final var sj = prepareShortTaskMessage(author, task, type, priority);
        sj.add("#tasks #tid" + id);

        TaskStatusChange status = null;
        if (isCancelled()) {
            sj.add("❌ Задача отменена");
        } else if (isFinalized()) {
            sj.add("\uD83C\uDFC6 Задача выполнена");
        } else {
            sj.add("");
            sj.add("🕵️‍♂️ <b>Текущий статус задачи:</b>");
            status = appendGroupStatus(sj, group, event);
            appendStateInformation(sj);
        }

        doOnReady.accept(sj.toString(), TaskKeyboardFormer.makeKeyboard(this, false, List.of(), status));
    }

    public void updateMessage() {
        log.info("Updating task message...");

        try {
            final var userContextService = UserContextService.getInstance();

            final var event = ConfigurationHolder.getConfigurationFromSingleton().getEvent();
            final var author = userContextService.findContextForExistingUser(authorId);

            final var sj = prepareShortTaskMessage(author, task, type, priority);
            sj.add("#tasks #tid" + id);

            final var groupsWithStatus = new ArrayList<TaskStatusChange>();
            if (isCancelled()) {
                sj.add("❌ Задача отменена");
            } else if (isFinalized()) {
                sj.add("\uD83C\uDFC6 Задача выполнена");
            } else {
                sj.add("");
                sj.add("🕵️‍♂️ <b>Текущий статус задачи:</b>");
                for (final var group : groups) {
                    final var status = appendGroupStatus(sj, group, event);
                    if (status != null) {
                        groupsWithStatus.add(status);
                    }
                }
            }

            appendStateInformation(sj);

            final var markup = TaskKeyboardFormer.makeKeyboard(this, true, groupsWithStatus, null);

            TelegramBot.getInstance().sendMessageEdit(chatId, messageId, cfg -> {
                cfg.text(sj.toString());
                cfg.replyMarkup(markup);
            });
        } catch (TelegramApiException tapie) {
            log.error("Failed to send message", tapie);
        }
    }

    private TaskStatusChange appendGroupStatus(StringJoiner sj, String group, BotEventConfiguration event) {
        final var taskStatusChangeService = TaskStatusChangeService.getInstance();
        final var userContextService = UserContextService.getInstance();

        final var eventGroup = event.findGroupByName(group);

        final var status = taskStatusChangeService.findMostRecent(id, eventGroup.getShortName());
        //log.debug ("Most recent status change for {} task and {} group : {}", id, group, status);

        if (!isCheck()) {
            sj.add("");
        }

        if (status == null) {
            sj.add("<i><u>" + eventGroup.getDisplayName() + ":</u></i> 🙈 Не заметили задание");
        } else if (isCheck()) {
            final var changeAuthor = userContextService.findContextForExistingUser(status.getAuthorId());

            sj.add(
                    "<i><u>" + eventGroup.getDisplayName() + ":</u></i> " + status.getContent() + " @" + changeAuthor.getUsername() + " в " + DateUtils.dateFormatShort.format(status.getChangeDate())
            );
        } else if (isQuestion()) {
            final var changeAuthor = userContextService.findContextForExistingUser(status.getAuthorId());

            sj.add(
                    "<i><u>" + eventGroup.getDisplayName() + ":</u></i> @" + changeAuthor.getUsername() + " в " + DateUtils.dateFormatShort.format(status.getChangeDate())
            );
            sj.add(status.getContent());
        } else if (isTask()) {
            final var changeAuthor = userContextService.findContextForExistingUser(status.getAuthorId());

            sj.add("<i><u>" + eventGroup.getDisplayName() + ":</u></i> " + status.getContent());
            sj.add("⏰ " + DateUtils.dateFormat.format(status.getChangeDate()));
            sj.add("👤 @" + changeAuthor.getUsername());
        }

        return status;
    }

    private void appendStateInformation(StringJoiner sj) {
        if (isDisabled()) {
            sj.add("");

            if (stateEditorId != null && stateChangeDate != null) {
                final var userContextService = UserContextService.getInstance();
                final var editor = userContextService.findContextForExistingUser(stateEditorId);

                sj.add("⏯️ Задача приостановлена @" + editor.getUsername() + " в " + DateUtils.dateFormatShort.format(stateChangeDate));
            } else {
                sj.add("⏯️ Задача приостановлена");
            }
        }
    }

    public static StringJoiner prepareShortTaskMessage(UserContext user, String task, String type, Integer priority) {
        final var sj = new StringJoiner("\n");

        final var isCheck = TYPE_CHECK.equals(type);
        final var isQuestion = TYPE_QUESTION.equals(type);
        final var isTask = TYPE_TASK.equals(type);
        final var mentionAuthor = ConfigurationHolder.getConfigurationFromSingleton().isMentionTaskAuthor();
        final var authorTag = "@" + user.getUsername();
        final var authorSuffix = (mentionAuthor ? authorTag : "<code>" + authorTag + "</code>");

        if (isCheck) {
            sj.add("‼️ <b>Новая проверка от</b> " + authorSuffix + " ‼️");
        } else if (isQuestion) {
            sj.add("‼️ <b>Новый вопрос от</b> " + authorSuffix + " ‼️");
        } else if (isTask) {
            sj.add("‼️ <b>Новая задача от</b> " + authorSuffix + " ‼️");
        } else {
            throw new IllegalStateException("Unknown state");
        }

        if (priority != null) {
            switch (priority) {
                case 1 -> sj.add("🔴 <b>Высокий приоритет</b>");
                case 2 -> sj.add("🟡 <b>Средний приоритет</b>");
                case 3 -> sj.add("🟢 <b>Низкий приоритет</b>");
            }
        }

        sj.add("");
        sj.add(task);

        return sj;
    }

}
