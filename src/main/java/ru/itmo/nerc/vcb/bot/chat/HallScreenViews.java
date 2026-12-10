package ru.itmo.nerc.vcb.bot.chat;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;

import ru.itmo.nerc.vcb.bot.chat.task.TaskContext;
import ru.itmo.nerc.vcb.bot.chat.task.service.TaskContextService;
import ru.itmo.nerc.vcb.bot.chat.task.service.TaskStatusChangeService;
import ru.itmo.nerc.vcb.bot.user.UserContext;
import ru.itmo.nerc.vcb.bot.user.UserContextService;
import ru.itmo.nerc.vcb.bot.user.UserRole;
import ru.itmo.nerc.vcb.cfg.BotEventConfiguration;
import ru.itmo.nerc.vcb.cfg.ConfigurationHolder;
import ru.itmo.nerc.vcb.db.DatabaseService;

final class HallScreenViews {
    private HallScreenViews() {
    }

    private static final int PAGE_SIZE = 8;

    static final class View {
        String text;
        private final long revision;
        final List<InlineKeyboardRow> rows = new ArrayList<>();
        final List<String> actions = new ArrayList<>();

        View(long revision, String text) {
            this.revision = revision;
            this.text = text;
        }

        void action(String label, String action) {
            actions.add(action);
            callback(label, "nav:" + revision + ":" + action);
        }

        void callback(String label, String data) {
            row(InlineKeyboardButton.builder().text(label).callbackData(data).build());
        }

        void inline(String label, String query) {
            row(InlineKeyboardButton.builder().text(label).switchInlineQuery(query).build());
        }

        void row(InlineKeyboardButton button) {
            InlineKeyboardRow row = new InlineKeyboardRow();
            row.add(button);
            rows.add(row);
        }
    }

    private static String clip(String value, int limit) {
        if (value == null) return "";
        return value.codePointCount(0, value.length()) > limit ? value.substring(0, value.offsetByCodePoints(0, limit - 1)) + "…" : value;
    }

    static boolean participant(UserContext user) {
        return user.hasPermissions(UserRole.PARTICIPANT);
    }

    static boolean moderator(UserContext user) {
        return user.hasPermissions(UserRole.MODERATOR);
    }

    private static String hall(UserContext user) {
        return Objects.toString(user.getGroup(), "не выбран");
    }

    static View view(String page, long revision, UserContext user, boolean tracker, boolean directDelivery) throws TelegramApiException {
        var event = ConfigurationHolder.getConfigurationFromSingleton().getEvent();
        var groups = event.getGroups() == null ? List.<BotEventConfiguration.EventGroup>of() : event.getGroups();
        View v = new View(revision, "");
        String back = "home";
        String[] parts = page.split("/");
        switch (parts[0]) {
            case "home" -> {
                v.text = event.getName() + "\n\nРоль: " + user.getRole().getDisplayName() + (participant(user) ? "\nЗал: " + hall(user) : "");
                if (tracker) {
                    v.callback("Мои задачи", "tr:list:0");
                    v.action("Создать задачу", "newtask");
                }
                if (participant(user)) {
                    v.action("Проверки и задания залов", "checks/0");
                    v.action("Мой зал", user.getGroup() == null ? "halls/0" : "mygroup/0");
                    v.action("Событие", "event");
                }
                if (moderator(user)) v.action("Управление залами", "manage");
                v.action(participant(user) ? "Сменить роль" : "Ввести код роли", "auth");
                v.action("Справка", "help");
                return v;
            }
            case "help" -> v.text = UserChatContext.helpText(user, tracker);
            case "mygroup" -> {
                var group = UserChatContext.myGroup(user);
                int offset = Integer.parseInt(parts[1]);
                v.text = group.text(offset, PAGE_SIZE);
                pages(v, "mygroup", offset, group.members().size() > offset + PAGE_SIZE);
                v.action(user.getGroup() == null ? "Выбрать зал" : "Сменить зал", "halls/0");
            }
            case "auth" -> v.text = "Доступ к залам\n\nОтправьте личным сообщением код роли от координатора.";
            case "newtask" ->
                v.text = "Новая задача\n\nНапишите одним сообщением, что нужно сделать. Затем выберите команды.";
            case "event" -> {
                v.text = event.getName();
                if (event.getTimetable() != null && event.getTimetable().getActivities() != null) {
                    StringBuilder schedule = new StringBuilder(v.text);
                    for (var item : event.getTimetable().getActivities()) {
                        schedule.append("\n").append(ru.itmo.nerc.vcb.db.DateUtils.dateFormatNoSeconds.format(item.getFrom())).append(" · ").append(item.getActivity());
                    }
                    v.text = clip(schedule.toString(), 3700);
                }
            }
            case "halls", "members" -> {
                boolean roster = parts[0].equals("members");
                int offset = Integer.parseInt(parts[1]);
                v.text = roster ? "Участники по залам\n\nВыберите зал." : "Мой зал: " + hall(user) + "\n\nВыберите зал, от которого будете отвечать.";
                for (int i = offset; i < Math.min(offset + PAGE_SIZE, groups.size()); i++) {
                    var g = groups.get(i);
                    v.action((!roster && Objects.equals(user.getGroup(), g.getShortName()) ? "✓ " : "") + g.getDisplayName(), (roster ? "roster/" : "join/") + i);
                }
                if (!roster && user.getGroup() != null) v.action("Покинуть зал", "leave");
                pages(v, parts[0], offset, groups.size() > offset + PAGE_SIZE);
                if (roster) back = "manage";
            }
            case "roster" -> {
                var group = groups.get(Integer.parseInt(parts[1]));
                var members = UserContextService.getInstance().findGroupMembers(group.getShortName());
                StringBuilder list = new StringBuilder(group.getDisplayName()).append(" · ").append(members.size());
                for (var member : members)
                    list.append("\n").append(member.getUsername() == null ? member.getUserId() : "@" + member.getUsername());
                v.text = clip(list.toString(), 3600);
                back = "members/0";
            }
            case "manage" -> {
                v.text = "Управление залами";
                v.action("Новая проверка, вопрос или задание", "compose");
                v.action("Настроить залы для чата", "binding");
                v.action("Составы залов", "members/0");
                v.action("Очистить составы…", "clear");
            }
            case "compose" -> {
                v.text = "Публикация для залов\n\nНапишите, что проверить или сделать.";
                var draft = HallCompose.load(user.getUserId());
                back = !draft.title().isEmpty() ? "publish/0" : "manage";
            }
            case "publication-type" -> {
                v.text = "Тип публикации";
                v.action("Задание", "type/task");
                v.action("Вопрос", "type/question");
                v.action("Проверка", "type/check");
                back = "publish/" + parts[1];
            }
            case "publish", "bind" -> {
                boolean binding = parts[0].equals("bind");
                int offset = Integer.parseInt(parts[1]);
                var draft = HallCompose.load(user.getUserId());
                v.text = (binding ? "Привязать чат к залам" : draft.title()) + "\n\nВыберите залы: " + (draft.groups().isEmpty() ? "пока не выбраны" : String.join(", ", draft.groups()));
                if (!binding && !groups.isEmpty()) {
                    boolean all = groups.stream().allMatch(g -> draft.groups().contains(g.getShortName()));
                    v.action(all ? "✓ Все залы" : "Все залы", all ? "clear-selection" : "select-all");
                }
                for (int i = offset; i < Math.min(offset + PAGE_SIZE, groups.size()); i++) {
                    var g = groups.get(i);
                    v.action((draft.groups().contains(g.getShortName()) ? "✓ " : "") + g.getDisplayName(), "toggle/" + i);
                }
                pages(v, parts[0], offset, groups.size() > offset + PAGE_SIZE);
                if (draft.taskId() > 0 && !draft.groups().isEmpty()) {
                    v.text += "\nВыберите тип, чтобы сохранить изменения.";
                    v.action("Сохранить как проверку", "save/check");
                    v.action("Сохранить как вопрос", "save/question");
                    v.action("Сохранить как задание", "save/task");
                } else if (directDelivery && !binding && draft.taskId() == 0) {
                    if (!draft.groups().isEmpty()) v.action("Отправить", "dispatch");
                    String label = switch (draft.type()) {
                        case "check" -> "Проверка";
                        case "question" -> "Вопрос";
                        default -> "Задание";
                    };
                    v.action("Тип: " + label, "publication-type/" + offset);
                }
                if (draft.taskId() == 0 && !draft.groups().isEmpty()) {
                    String query = draft.query(binding);
                    if (query.length() <= 256) {
                        v.inline("Выбрать чат и опубликовать", query);
                        v.text += binding ? "\nВ выбранном чате подтвердите привязку." : "\nВ выбранном чате нажмите нужный тип публикации.";
                    } else if (binding || !directDelivery) {
                        v.text += "\nТекст для Telegram слишком длинный. Сократите описание или список залов.";
                    }
                }
                if (!binding) v.action("Изменить описание", "compose");
                if (draft.taskId() > 0) back = "task/" + draft.taskId();
                else back = "manage";
            }
            case "clear" -> {
                v.text = "Очистить составы всех залов?\n\nВолонтёрам придётся выбрать зал заново.";
                v.action("Да, очистить составы", "clear-confirm");
                back = "manage";
            }
            case "checks" -> {
                int offset = Integer.parseInt(parts[1]);
                v.text = "Проверки и задания · зал " + hall(user);
                var tasks = visibleTasks(user, offset);
                if (tasks.isEmpty()) v.text += "\n\nПока нет проверок или заданий.";
                for (var entry : tasks.subList(0, Math.min(PAGE_SIZE, tasks.size()))) {
                    v.action("#" + entry.id + " · " + clip(entry.text, 48), "task/" + entry.id);
                }
                pages(v, "checks", offset, tasks.size() > PAGE_SIZE);
                if (user.getGroup() == null) v.action("Выбрать зал", "halls/0");
            }
            case "task", "answer" -> {
                long id = Long.parseLong(parts[1]);
                var task = TaskContextService.getInstance().findContext(id);
                if (!visible(task, user)) {
                    v.text = "Карточка недоступна для текущего зала.";
                    back = "checks/0";
                    break;
                }
                if (parts[0].equals("answer")) {
                    v.text = "#" + id + " · " + clip(task.getTask(), 1000) + "\n\nОтправьте комментарий одним сообщением.";
                    back = "task/" + id;
                    break;
                }
                v.text = "#" + id + " · " + task.getState().getPresentation() + "\n\n" + clip(task.getTask(), 1600);
                if (user.getGroup() != null && task.getGroups().contains(user.getGroup())) {
                    var last = TaskStatusChangeService.getInstance().findMostRecent(id, user.getGroup());
                    v.text += "\n\nОтвет зала: " + (last == null ? "ждём ответа" : clip(last.getContent(), 800));
                    if (task.isEnabled()) {
                        if (task.isCheck()) {
                            v.action("✅ Готовы", "mark/ok/" + task.getCallbackRevision());
                            v.action("⏳ Нужно время", "mark/wait/" + task.getCallbackRevision());
                            v.action("❌ Проблема", "mark/fail/" + task.getCallbackRevision());
                        } else if (task.isTask()) {
                            v.action("В процессе", "mark/working/" + task.getCallbackRevision());
                            v.action("Выполнили", "mark/done/" + task.getCallbackRevision());
                        }
                        v.action("Написать ответ", "answer/" + id + "/" + task.getCallbackRevision());
                    }
                }
                if (moderator(user)) {
                    if (!task.isCancelled() && !task.isFinalized()) {
                        v.action("Изменить задание", "edit-hall/" + id);
                        v.action(task.isEnabled() ? "Приостановить" : "Возобновить", "cmd/activationtask/" + task.getState() + "/" + task.getCallbackRevision());
                    }
                    if (!task.isCancelled())
                        v.action(task.isFinalized() ? "Вернуть в работу" : "Завершить", "cmd/finallizationtask/" + task.getState() + "/" + task.getCallbackRevision());
                    if (!task.isFinalized())
                        v.action(task.isCancelled() ? "Восстановить" : "Отменить задание", "cmd/cancellationtask/" + task.getState() + "/" + task.getCallbackRevision());
                    if (task.isEnabled() && !task.getGroups().isEmpty())
                        v.action("Напомнить залам", "cmd/pingtask/" + task.getState() + "/" + task.getCallbackRevision());
                }
                back = "checks/0";
            }
            default -> {
                return view("home", revision, user, tracker, directDelivery);
            }
        }
        if (!back.equals("home")) v.action("‹ Назад", back);
        v.callback("⌂ Главная", "nav:home");
        return v;
    }

    static boolean visible(TaskContext task, UserContext user) {
        return task != null && participant(user) && ((user.getGroup() != null && task.getGroups().contains(user.getGroup())) || (moderator(user) && task.getAuthorId() == user.getUserId()));
    }

    private record TaskEntry(long id, String text) {
    }

    private static List<TaskEntry> visibleTasks(UserContext user, int offset) throws TelegramApiException {
        try (var db = DatabaseService.getInstance().openConnection(); var q = db.prepareStatement("""
                SELECT id,task FROM task WHERE (instr(','||groups||',', ','||?||',') > 0 OR (? AND author_id=?))
                ORDER BY id DESC LIMIT ? OFFSET ?
                """)) {
            q.setString(1, user.getGroup());
            q.setBoolean(2, moderator(user));
            q.setLong(3, user.getUserId());
            q.setInt(4, PAGE_SIZE + 1);
            q.setInt(5, offset);
            List<TaskEntry> tasks = new ArrayList<>();
            try (var rs = q.executeQuery()) {
                while (rs.next()) tasks.add(new TaskEntry(rs.getLong(1), rs.getString(2)));
            }
            return tasks;
        } catch (SQLException e) {
            throw new TelegramApiException("Cannot list hall checks", e);
        }
    }

    private static void pages(View v, String page, int offset, boolean more) {
        if (offset > 0) v.action("‹ Предыдущие", page + "/" + Math.max(0, offset - PAGE_SIZE));
        if (more) v.action("Следующие ›", page + "/" + (offset + PAGE_SIZE));
    }

    static boolean allowed(String page, UserContext user, boolean tracker) {
        return switch (page.split("/")[0]) {
            case "home", "auth", "help" -> true;
            case "tracker", "newtask" -> tracker;
            case "manage", "clear", "members", "roster", "publication-type", "publish", "bind", "compose" ->
                moderator(user);
            default -> participant(user);
        };
    }

}
