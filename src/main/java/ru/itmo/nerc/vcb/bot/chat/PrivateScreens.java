package ru.itmo.nerc.vcb.bot.chat;

import static ru.itmo.nerc.vcb.bot.chat.HallScreenViews.*;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;

import org.antlr.v4.runtime.misc.Pair;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import ru.itmo.nerc.vcb.bot.chat.ex.CommandProcessingException;
import ru.itmo.nerc.vcb.bot.chat.service.ChatContextService;
import ru.itmo.nerc.vcb.bot.chat.task.TaskContext;
import ru.itmo.nerc.vcb.bot.chat.task.service.TaskContextService;
import ru.itmo.nerc.vcb.bot.tracker.TrackerBridge;
import ru.itmo.nerc.vcb.bot.tracker.HallDispatch;
import ru.itmo.nerc.vcb.bot.user.UserContext;
import ru.itmo.nerc.vcb.bot.user.UserContextService;
import ru.itmo.nerc.vcb.bot.user.UserRole;
import ru.itmo.nerc.vcb.cfg.ConfigurationHolder;
import ru.itmo.nerc.vcb.db.DatabaseService;

/** Commands open a new private message; navigation edits the current card. */
public final class PrivateScreens {
    private static final Object[] LOCKS = IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();
    private static final long UPDATE_WINDOW = Duration.ofDays(6).toMillis();
    private final TelegramClient client;

    private final HallDispatch halls;

    public PrivateScreens(TelegramClient client) {
        this(client, null);
    }

    public PrivateScreens(TelegramClient client, HallDispatch halls) {
        this.client = client;
        this.halls = halls;
    }

    private record State(int message, String page, long revision, long update, long time, String hallDescription) {
        boolean older(long id) {
            return id < update && System.currentTimeMillis() - time < UPDATE_WINDOW;
        }
    }

    private static Object lock(long chat) {
        return LOCKS[Math.floorMod(Long.hashCode(chat), LOCKS.length)];
    }

    private static State state(long chat) throws TelegramApiException {
        try (var db = DatabaseService.getInstance().openConnection(); var q = db.prepareStatement("SELECT message_id,page,revision,update_id,updated_at,hall_description FROM private_screen WHERE chat_id=?")) {
            q.setLong(1, chat);
            try (var row = q.executeQuery()) {
                return row.next() ? new State(row.getInt(1), row.getString(2), row.getLong(3), row.getLong(4), row.getLong(5), row.getString(6)) : new State(0, "home", 0, -1, 0, null);
            }
        } catch (SQLException e) {
            throw new TelegramApiException("Cannot read chat navigation", e);
        }
    }

    private static void store(long chat, int message, String page, long revision, long update, String hallDescription) throws TelegramApiException {
        try (var db = DatabaseService.getInstance().openConnection(); var q = db.prepareStatement("INSERT OR REPLACE INTO private_screen(chat_id,message_id,page,revision,update_id,updated_at,hall_description) VALUES(?,?,?,?,?,?,?)")) {
            q.setLong(1, chat);
            q.setInt(2, message);
            q.setString(3, page);
            q.setLong(4, revision);
            q.setLong(5, update);
            q.setLong(6, System.currentTimeMillis());
            q.setString(7, hallDescription);
            q.executeUpdate();
            try (var prune = db.prepareStatement("DELETE FROM private_screen_commands WHERE chat_id=? AND update_id<=?")) {
                prune.setLong(1, chat);
                prune.setLong(2, update);
                prune.executeUpdate();
            }
        } catch (SQLException e) {
            throw new TelegramApiException("Cannot save chat navigation", e);
        }
    }

    /** Persist command origin before handing off to the asynchronous tracker. */
    public void prepareTrackerCommand(long chat, long updateId) throws TelegramApiException {
        prepareTrackerOrigin(chat, updateId, 0);
    }

    /** Keep the clicked message through asynchronous delivery and process restarts. */
    public void prepareTrackerCallback(long chat, long updateId, int messageId) throws TelegramApiException {
        if (messageId <= 0) throw new IllegalArgumentException("Invalid callback message");
        prepareTrackerOrigin(chat, updateId, messageId);
    }

    private void prepareTrackerOrigin(long chat, long updateId, int messageId) throws TelegramApiException {
        synchronized (lock(chat)) {
            var current = state(chat);
            if (current.older(updateId) || current.update == updateId && System.currentTimeMillis() - current.time < UPDATE_WINDOW)
                return;
            try (var db = DatabaseService.getInstance().openConnection(); var prune = db.prepareStatement("DELETE FROM private_screen_commands WHERE created_at < ?"); var insert = db.prepareStatement("INSERT OR IGNORE INTO private_screen_commands(chat_id,update_id,created_at,message_id) VALUES(?,?,?,?)")) {
                prune.setLong(1, System.currentTimeMillis() - UPDATE_WINDOW);
                prune.executeUpdate();
                insert.setLong(1, chat);
                insert.setLong(2, updateId);
                insert.setLong(3, System.currentTimeMillis());
                insert.setInt(4, messageId);
                insert.executeUpdate();
            } catch (SQLException e) {
                throw new TelegramApiException("Cannot save command origin", e);
            }
        }
    }

    private static Integer pendingMessage(long chat, long updateId) throws TelegramApiException {
        try (var db = DatabaseService.getInstance().openConnection(); var q = db.prepareStatement("SELECT message_id FROM private_screen_commands WHERE chat_id=? AND update_id=?")) {
            q.setLong(1, chat);
            q.setLong(2, updateId);
            try (var rows = q.executeQuery()) {
                return rows.next() ? rows.getInt(1) : null;
            }
        } catch (SQLException e) {
            throw new TelegramApiException("Cannot read command origin", e);
        }
    }

    private static State fresh(State current) {
        return new State(0, current.page, current.revision, current.update, current.time, null);
    }

    public void showTracker(long chat, String text, InlineKeyboardMarkup keyboard, long updateId) throws TelegramApiException {
        showTracker(chat, text, keyboard, updateId, null, null, false);
    }

    public void showTracker(long chat, String text, InlineKeyboardMarkup keyboard, long updateId, String hallDescription, String hallCallback, boolean hasSelectedTeams) throws TelegramApiException {
        synchronized (lock(chat)) {
            var current = state(chat);
            if (current.older(updateId) || current.update == updateId && current.page.equals("tracker") && System.currentTimeMillis() - current.time < UPDATE_WINDOW)
                return;
            Integer origin = pendingMessage(chat, updateId);
            State target = origin == null ? current : new State(origin, current.page, current.revision, current.update, current.time, null);
            String hallTitle = null;
            if (keyboard != null && hallDescription != null && !hallDescription.isBlank() && hallCallback != null && moderator(UserContextService.getInstance().findContextForExistingUser(chat))) {
                var hall = keyboard.getKeyboard().stream().flatMap(List::stream).filter(button -> hallCallback.equals(button.getCallbackData())).findFirst();
                if (hall.isPresent()) {
                    if (hasSelectedTeams) {
                        var teamAction = new InlineKeyboardRow();
                        String name = hall.get().getText();
                        String label = name.startsWith("✓ ") ? "Убрать " + name.substring(2) + " из команд" : "Добавить " + name + " к командам";
                        teamAction.add(InlineKeyboardButton.builder().text(label).callbackData(hallCallback).build());
                        var rows = new ArrayList<>(keyboard.getKeyboard());
                        rows.add(teamAction);
                        keyboard = new InlineKeyboardMarkup(rows);
                    }
                    hall.get().setCallbackData("nav:" + (current.revision + 1) + ":create-hall");
                    hallTitle = hallDescription;
                }
            }
            render(chat, target, "tracker", updateId, text, keyboard, hallTitle);
        }
    }

    private void render(long chat, State current, String page, long updateId, String text, InlineKeyboardMarkup keyboard) throws TelegramApiException {
        render(chat, current, page, updateId, text, keyboard, null);
    }

    private void render(long chat, State current, String page, long updateId, String text, InlineKeyboardMarkup keyboard, String hallTitle) throws TelegramApiException {
        String parseMode = page.equals("help") ? "HTML" : null;
        int id = current.message;
        if (id != 0) {
            try {
                client.execute(EditMessageText.builder().chatId(chat).messageId(id).text(text).parseMode(parseMode).replyMarkup(keyboard).build());
            } catch (TelegramApiRequestException e) {
                String reason = Objects.toString(e.getApiResponse(), "");
                if (reason.contains("message to edit not found") || reason.contains("message can't be edited")) {
                    id = 0;
                } else if (!reason.contains("message is not modified")) {
                    throw e;
                }
            }
        }
        if (id == 0) {
            id = client.execute(SendMessage.builder().chatId(chat).text(text).parseMode(parseMode).replyMarkup(keyboard).build()).getMessageId();
        }
        store(chat, id, page, current.revision + 1, updateId, hallTitle);
    }

    private void show(long chat, State current, String page, long updateId, UserContext user, boolean tracker, String notice) throws TelegramApiException {
        if (!allowed(page, user, tracker)) page = "home";
        var v = view(page, current.revision + 1, user, tracker, halls != null);
        String text = notice.isEmpty() ? v.text : notice + "\n\n" + v.text;
        render(chat, current, page, updateId, text, new InlineKeyboardMarkup(v.rows));
    }

    private void ack(Update update, String text) throws TelegramApiException {
        client.executeAsync(AnswerCallbackQuery.builder().callbackQueryId(update.getCallbackQuery().getId()).text(text).build());
    }

    private static String trackerPrompt(String action) {
        if (action.startsWith("ti:edit:"))
            return "Изменить описание\n\nОтправьте новое описание задачи одним сообщением.";
        if (action.startsWith("ti:ask:")) return "Вопрос по задаче\n\nНапишите вопрос одним сообщением.";
        return "Ответ на вопрос\n\nНапишите ответ одним сообщением.";
    }

    public boolean consume(Update update, TrackerBridge bridge) throws TelegramApiException {
        var callback = update.getCallbackQuery();
        Message message = callback == null ? update.getMessage() : callback.getMessage() instanceof Message m ? m : null;
        if (message == null || !message.isUserMessage()) return false;
        User sender = callback == null ? message.getFrom() : callback.getFrom();
        if (sender == null || !Boolean.FALSE.equals(sender.getIsBot()) || !sender.getId().equals(message.getChatId()))
            return false;
        String action = callback == null ? null : callback.getData();
        if (callback != null && (action == null || !action.startsWith("nav:") && !action.startsWith("ti:")))
            return false;
        String input = message.getText();
        if (callback == null && input == null) return false;
        String command = input == null ? "" : input.strip().split("\\s+", 2)[0].split("@", 2)[0];
        if (callback == null && command.startsWith("/") && (!input.strip().matches("/[a-zA-Z]+(?:@\\w+)?") || !List.of("/start", "/menu", "/cancel", "/help", "/mygroup", "/newtask").contains(command) || command.equals("/newtask") && bridge == null))
            return false;
        long chat = message.getChatId();
        long updateId = update.getUpdateId();
        synchronized (lock(chat)) {
            var context = (UserChatContext) ChatContextService.getInstance().findContextForChat(message.getChat(), null);
            if (callback == null && !context.pendings.isEmpty() && !command.equals("/cancel") && !command.equals("/menu"))
                return false;
            State current = state(chat);
            if (callback == null && message.getReplyToMessage() != null && message.getReplyToMessage().getMessageId() != current.message)
                return false;
            boolean tracker = bridge != null;
            var user = UserContextService.getInstance().findContextForUser(sender).setPrivateChatId(chat);
            if (current.older(updateId) || current.update == updateId && System.currentTimeMillis() - current.time < UPDATE_WINDOW) {
                if (callback != null) ack(update, "Откройте актуальный экран.");
                return true;
            }
            if (callback != null) {
                if (action.equals("nav:home") || tracker && action.equals("nav:newtask")) {
                    context.pendings.clear();
                    ack(update, null);
                    show(chat, new State(message.getMessageId(), current.page, current.revision, current.update, current.time, null), action.equals("nav:home") ? "home" : "newtask", updateId, user, tracker, "");
                    return true;
                }
                if (tracker && action.matches("ti:(ask|reply|edit):[1-9][0-9]{0,18}:[0-9]{1,19}") && (action.startsWith("ti:ask:") || message.getMessageId() == current.message && current.page.equals("tracker"))) {
                    InlineKeyboardRow back = new InlineKeyboardRow();
                    back.add(InlineKeyboardButton.builder().text("‹ К задаче").callbackData("tr:open:" + action.split(":")[2]).build());
                    back.add(InlineKeyboardButton.builder().text("⌂ Главная").callbackData("nav:home").build());
                    ack(update, null);
                    // Assignment notifications are independent cards; bind input to the clicked card.
                    // The tracker rechecks assignment, task state and generation on submission.
                    context.pendings.clear();
                    render(chat, new State(message.getMessageId(), current.page, current.revision, current.update, current.time, null), action, updateId, trackerPrompt(action), new InlineKeyboardMarkup(List.of(back)));
                    return true;
                }
                String prefix = "nav:" + current.revision + ":";
                if (message.getMessageId() != current.message || !action.startsWith(prefix) || !allowed(current.page, user, tracker) || current.page.startsWith("ti:")) {
                    ack(update, "Эта кнопка устарела. Откройте актуальный экран.");
                    return true;
                }
                String target = action.substring(prefix.length());
                if (tracker && current.page.equals("tracker") && target.equals("create-hall") && current.hallDescription != null && moderator(user)) {
                    ack(update, null);
                    if (current.hallDescription.length() > 1400) {
                        HallCompose.empty().save(chat);
                        show(chat, current, "compose", updateId, user, true, "Для публикации в залах сократите описание до 1400 символов.");
                    } else {
                        HallCompose.empty().withTitle(current.hallDescription).save(chat);
                        show(chat, current, "publish/0", updateId, user, true, "");
                    }
                    return true;
                }
                if (!view(current.page, current.revision, user, tracker, halls != null).actions.contains(target)) {
                    ack(update, "Действие больше недоступно.");
                    show(chat, current, "home", updateId, user, tracker, "");
                    return true;
                }
                ack(update, null);
                return navigate(update, message, context, current, target, user, bridge);
            }


            String page = switch (command) {
                case "/start", "/menu", "/cancel" -> "home";
                case "/help" -> "help";
                case "/mygroup" -> "mygroup/0";
                case "/newtask" -> "newtask";
                default -> null;
            };
            if (page != null) {
                context.pendings.clear();
                String notice = command.equals("/mygroup") && !participant(user) ? "Недостаточно прав для выполнения этой операции" : "";
                show(chat, fresh(current), page, updateId, user, tracker, notice);
                return true;
            }
            if (input.stripLeading().startsWith("/") || !context.pendings.isEmpty()) return false;
            if (moderator(user) && current.page.equals("compose")) {
                String title = input.strip();
                if (title.isEmpty() || title.length() > 1400) {
                    show(chat, current, "compose", updateId, user, tracker, "Введите описание от 1 до 1400 символов.");
                } else {
                    HallCompose.load(chat).withTitle(title).save(chat);
                    show(chat, current, "publish/0", updateId, user, tracker, "");
                }
            } else if (current.page.equals("auth")) {
                var roles = ConfigurationHolder.getConfigurationFromSingleton().getCredentials().getRoleAuthentication();
                for (UserRole role : UserRole.values()) {
                    if (input.strip().equals(roles.get(role))) {
                        user.setRole(role);
                        show(chat, current, "home", updateId, user, tracker, "Роль обновлена.");
                        return true;
                    }
                }
                show(chat, current, "auth", updateId, user, tracker, "Код не подошёл. Попробуйте ещё раз.");
            } else if (tracker && (current.page.equals("newtask") || current.page.startsWith("ti:"))) {
                if (input.isBlank()) {
                    show(chat, current, "home", updateId, user, tracker, "Получено пустое сообщение.");
                } else {
                    if (current.page.equals("newtask")) TrackerBridge.consumeNewTask(update, client, bridge, input);
                    else TrackerBridge.consumeTaskText(update, client, bridge, current.page, input);
                    // The tracker will replace this prompt after accepting the input.
                    store(chat, current.message, current.page, current.revision, updateId, null);
                }
            } else if (participant(user) && current.page.startsWith("answer/")) {
                long id = Long.parseLong(current.page.split("/")[1]);
                answer(message, context, current, id, input, "message:" + chat + ":" + message.getMessageId(), updateId, user, tracker);
            } else {
                return false;
            }
            return true;
        }
    }

    private void answer(Message message, UserChatContext context, State current, long id, String answer, String ref, long updateId, UserContext user, boolean tracker) throws TelegramApiException {
        String notice;
        try {
            var task = TaskContextService.getInstance().findContext(id);
            if (task == null) notice = "Задание больше недоступно.";
            else if (current.page.startsWith("answer/") && (current.page.split("/").length != 3 || !current.page.split("/")[2].equals(Long.toString(task.getCallbackRevision()))))
                notice = "Задание изменилось. Проверьте текущую карточку и отправьте ответ заново.";
            else if (user.getGroup() == null || !visible(task, user) || !task.getGroups().contains(user.getGroup()))
                notice = "Проверка недоступна для текущего зала.";
            else notice = context.saveAnswer(user, message, id, answer, ref) ? "Ответ сохранён." : "Ответ уже учтён.";
        } catch (CommandProcessingException e) {
            notice = e.getMessage().replaceAll("<[^>]+>", "");
        }
        show(message.getChatId(), current, "task/" + id, updateId, user, tracker, notice);
    }

    private boolean navigate(Update update, Message message, UserChatContext context, State current, String target, UserContext user, TrackerBridge bridge) throws TelegramApiException {
        boolean tracker = bridge != null;
        String page = target;
        String notice = "";
        long updateId = update.getUpdateId();
        long chat = message.getChatId();
        if (target.startsWith("type/")) {
            HallCompose.load(chat).withType(target.substring(5)).save(chat);
            page = "publish/" + current.page.split("/")[1];
        } else if (target.equals("dispatch")) {
            var draft = HallCompose.load(chat);
            try {
                long task = halls.enqueueNative(chat, current.revision, draft);
                page = "task/" + task;
                notice = "Поставлено в очередь · залов: " + draft.groups().size();
            } catch (IllegalArgumentException e) {
                notice = e.getMessage();
                page = current.page;
            }
        } else if (target.startsWith("edit-hall/")) {
            long taskId = Long.parseLong(target.substring(10));
            HallCompose.editing(TaskContextService.getInstance().findContext(taskId)).save(chat);
            page = "publish/0";
        } else if (target.startsWith("save/")) {
            var draft = HallCompose.load(chat);
            var task = TaskContextService.getInstance().findContext(draft.taskId());
            page = "task/" + draft.taskId();
            if (!moderator(user) || !visible(task, user) || !draft.originalVersion().equals(HallCompose.editing(task).originalVersion())) {
                notice = "Задание изменилось. Проверьте текущую карточку.";
            } else {
                task.editDetails(draft.title(), target.substring(5), draft.groups());
                for (String group : draft.groups()) task.broadcastTaskUpdateForGroup(group, true);
                notice = "Изменения сохранены.";
            }
        } else if (target.equals("binding")) {
            HallCompose.empty().save(chat);
            page = "bind/0";
        } else if (target.equals("compose") && current.page.equals("manage")) {
            HallCompose.empty().save(chat);
        } else if (target.equals("select-all") || target.equals("clear-selection")) {
            var groups = ConfigurationHolder.getConfigurationFromSingleton().getEvent().getGroups();
            List<String> selected = target.equals("select-all") ? groups.stream().map(g -> g.getShortName()).distinct().toList() : List.of();
            HallCompose.load(chat).withGroups(selected).save(chat);
            page = current.page;
        } else if (target.startsWith("toggle/")) {
            int index = Integer.parseInt(target.substring(7));
            var group = ConfigurationHolder.getConfigurationFromSingleton().getEvent().getGroups().get(index);
            HallCompose.load(chat).toggle(group.getShortName()).save(chat);
            page = current.page;
        } else if (target.startsWith("join/")) {
            int index = Integer.parseInt(target.substring(5));
            user.setGroup(ConfigurationHolder.getConfigurationFromSingleton().getEvent().getGroups().get(index).getShortName());
            page = "home";
        } else if (target.equals("leave")) {
            user.setGroup(null);
            page = "home";
        } else if (target.startsWith("mark/")) {
            long id = Long.parseLong(current.page.split("/")[1]);
            String content = switch (target.split("/")[1]) {
                case "ok" -> TaskContext.STATE_CHECK_OK;
                case "wait" -> TaskContext.STATE_CHECK_IN_PROCESS;
                case "fail" -> TaskContext.STATE_CHECK_FAILED;
                case "working" -> TaskContext.STATE_IN_PROCESS;
                case "done" -> TaskContext.STATE_DONE;
                default -> throw new IllegalStateException("unknown hall answer");
            };
            answer(message, context, current, id, content, "callback:" + update.getCallbackQuery().getId(), updateId, user, tracker);
            return true;
        } else if (target.equals("clear-confirm") || target.startsWith("cmd/")) {
            String command = "/groupsclear";
            String argument = "";
            page = "manage";
            if (target.startsWith("cmd/")) {
                long id = Long.parseLong(current.page.split("/")[1]);
                command = "/" + target.split("/")[1];
                argument = "id " + id;
                if (command.equals("/pingtask"))
                    argument += "; groups " + String.join(", ", TaskContextService.getInstance().findContext(id).getGroups());
                page = current.page;
            }
            try {
                context.processCommand(user, message, new Pair<>(command, argument));
                notice = "Готово.";
            } catch (CommandProcessingException e) {
                notice = e.getMessage().replaceAll("<[^>]+>", "");
            }
        }
        show(chat, current, page, updateId, user, tracker, notice);
        return true;
    }
}
