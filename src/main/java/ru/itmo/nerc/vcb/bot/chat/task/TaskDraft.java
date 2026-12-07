package ru.itmo.nerc.vcb.bot.chat.task;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

import lombok.With;
import ru.itmo.nerc.vcb.bot.InlineQueryProcessor;
import ru.itmo.nerc.vcb.bot.chat.ex.CommandProcessingException;
import ru.itmo.nerc.vcb.bot.chat.task.utils.TaskUtils;
import ru.itmo.nerc.vcb.cfg.BotEventConfiguration;

public record TaskDraft(String token, String task, List<String> groups, @With Message message) {

    private static final Pattern EDIT = Pattern.compile("draft ([a-f0-9-]+);\\s*(.*)", Pattern.DOTALL);
    private static final String GROUPS = "groups";
    private static final String TASK = "task";

    public static boolean isEditQuery(String query) {
        return EDIT.matcher(query).matches();
    }

    public static TaskDraft parse(String query, TaskDraft previous, BotEventConfiguration event) throws CommandProcessingException {
        var task = query.trim();
        List<String> groups = List.of();
        final var edit = EDIT.matcher(task);
        if (edit.matches()) {
            if (previous == null || !previous.token.equals(edit.group(1))) {
                throw new CommandProcessingException("Этот черновик устарел. Откройте конструктор заново.");
            }
            final var value = edit.group(2).trim();
            if (value.startsWith(GROUPS)) {
                task = previous.task;
                final var groupNames = InlineQueryProcessor.parseQuery(value).getGroups();
                groups = TaskUtils.decideGroups(event, groupNames).a;
                if (groups.isEmpty()) {
                    throw new CommandProcessingException("Выберите хотя бы одну группу для рассылки.");
                }
            } else if (value.startsWith(TASK)) {
                task = value.substring(TASK.length()).trim();
                groups = previous.groups;
            } else {
                throw new CommandProcessingException("Укажите groups или task для обновления черновика.");
            }
        }
        if (task.isBlank()) {
            throw new CommandProcessingException("Введите текст задачи.");
        }
        return new TaskDraft(UUID.randomUUID().toString(), task, groups, null);
    }

    public String preview() {
        return "Черновик задачи\n\n" + task + "\n\nГруппы: " + (groups.isEmpty() ? "не указаны" : String.join(", ", groups));
    }

    public InlineKeyboardMarkup keyboard() {
        final var rows = new ArrayList<InlineKeyboardRow>();
        final var prefix = "draft %s; ".formatted(token);
        final var groupsQuery = prefix + GROUPS + " " + String.join(", ", groups);
        final var textQuery = prefix + TASK + " " + task;
        rows.add(new InlineKeyboardRow(InlineKeyboardButton.builder().text("Изменить текст").switchInlineQueryCurrentChat(textQuery).build(), InlineKeyboardButton.builder().text("Указать группы").switchInlineQueryCurrentChat(groupsQuery).build()));
        if (!groups.isEmpty()) {
            rows.add(new InlineKeyboardRow(button("Создать задачу", TaskContext.TYPE_TASK), button("Создать вопрос", TaskContext.TYPE_QUESTION), button("Создать проверку", TaskContext.TYPE_CHECK)));
        }
        return new InlineKeyboardMarkup(rows);
    }

    private InlineKeyboardButton button(String label, String type) {
        return InlineKeyboardButton.builder().text(label).callbackData("/publishdraft " + type).build();
    }
}
