package ru.itmo.nerc.vcb.bot.chat;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.ApiResponse;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import static org.junit.jupiter.api.Assertions.*;

class TestPrivateScreens {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FROM = "{\"id\":945,\"first_name\":\"X\",\"is_bot\":false}";
    private static final String CHAT = "{\"id\":945,\"type\":\"private\"}";

    private Update text(int seq, String text) throws Exception {
        return JSON.readValue("{\"update_id\":" + seq + ",\"message\":{\"message_id\":" + seq + ",\"chat\":" + CHAT + ",\"from\":" + FROM + ",\"text\":" + JSON.writeValueAsString(text) + "}}", Update.class);
    }

    private Update tap(int seq, int message, String action) throws Exception {
        return JSON.readValue("{\"update_id\":" + seq + ",\"callback_query\":{\"id\":\"cb" + seq + "\",\"data\":" + JSON.writeValueAsString(action) + ",\"from\":" + FROM + ",\"message\":{\"date\":123,\"message_id\":" + message + ",\"chat\":" + CHAT + "}}}", Update.class);
    }

    @Test
    void singleMessageSurvivesReopeningStaleButtonsAndDeletion(@TempDir Path temp) throws Exception {
        var config = temp.resolve("event.yml");
        Files.writeString(config, """
                credentials:
                    botName: loopback
                    roleAuthentication: {PARTICIPANT: join-test}
                database:
                    filename: %s
                event:
                    name: ICPC
                    groups: [{shortName: C, displayName: Hall C}]
                """.formatted(temp.resolve("bot.sqlite")));
        // Upgrade from the previously deployed command-origin schema without losing queued commands.
        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("bot.sqlite")); var sql = db.createStatement()) {
            sql.execute("CREATE TABLE private_screen_commands(chat_id INTEGER NOT NULL, update_id INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(chat_id,update_id))");
            sql.execute("INSERT INTO private_screen_commands VALUES(999,1,1)");
        }
        String old = System.getProperty("bot.configuration.file");
        System.setProperty("bot.configuration.file", config.toString());
        try {
            List<Object> sent = new ArrayList<>();
            boolean[] deleted = {false};
            var telegram = (TelegramClient) Proxy.newProxyInstance(TelegramClient.class.getClassLoader(), new Class<?>[]{TelegramClient.class}, (proxy, method, args) -> {
                sent.add(args[0]);
                if (args[0] instanceof AnswerCallbackQuery) return CompletableFuture.completedFuture(true);
                if (args[0] instanceof SendMessage) {
                    var message = new Message();
                    message.setChat(new org.telegram.telegrambots.meta.api.objects.chat.Chat(945L, "private"));
                    message.setMessageId(sent.stream().filter(SendMessage.class::isInstance).count() > 1 ? 52 : 51);
                    return message;
                }
                if (args[0] instanceof org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageReplyMarkup)
                    return new Message();
                if (deleted[0]) {
                    var error = new ApiResponse<>(false, 400, "Bad Request: message to edit not found", null, null);
                    throw new TelegramApiRequestException("edit", error);
                }
                return true;
            });
            var first = new PrivateScreens(telegram);
            for (var command : List.of("/authenticate", "/join", "/subscribe", "/groupsclear", "/createtask type task; task hello", "/authenticate@another_bot")) {
                assertFalse(first.consume(text(9, command), null), command);
            }
            assertFalse(first.consume(text(9, "plain message"), null));
            assertTrue(first.consume(text(10, "/start"), null));
            try (var db = ru.itmo.nerc.vcb.db.DatabaseService.getInstance().openConnection(); var sql = db.createStatement(); var row = sql.executeQuery("SELECT message_id FROM private_screen_commands WHERE chat_id=999")) {
                assertTrue(row.next());
                assertEquals(0, row.getInt(1), "Existing queued commands retain new-message semantics after migration");
            }
            var home = (SendMessage) sent.getLast();
            var auth = ((InlineKeyboardMarkup) home.getReplyMarkup()).getKeyboard().getFirst().getFirst().getCallbackData();
            first.consume(tap(11, 51, auth), null);
            assertEquals(51, ((EditMessageText) sent.getLast()).getMessageId());
            var reopened = new PrivateScreens(telegram);
            reopened.consume(text(12, "invalid"), null);
            assertTrue(((EditMessageText) sent.getLast()).getText().contains("Код не подошёл"));
            reopened.consume(text(13, "join-test"), null);
            String hallButton = ((EditMessageText) sent.getLast()).getReplyMarkup().getKeyboard().stream().flatMap(List::stream).filter(b -> b.getText().equals("Мой зал")).findFirst().orElseThrow().getCallbackData();
            reopened.consume(tap(14, 51, hallButton), null);
            var chooseC = ((EditMessageText) sent.getLast()).getReplyMarkup().getKeyboard().getFirst().getFirst().getCallbackData();
            reopened.consume(tap(15, 51, chooseC), null);
            assertTrue(((EditMessageText) sent.getLast()).getText().contains("Зал: C"));
            reopened.consume(tap(16, 51, chooseC), null);
            assertTrue(((AnswerCallbackQuery) sent.getLast()).getText().contains("устарела"));
            int before = sent.size();
            reopened.showTracker(945, "late", null, 14);
            assertEquals(before, sent.size());
            deleted[0] = true;
            reopened.consume(text(17, "/menu"), null);
            assertInstanceOf(SendMessage.class, sent.getLast());
            assertEquals(2, sent.stream().filter(SendMessage.class::isInstance).count());
            reopened.consume(tap(18, 51, hallButton), null);
            assertTrue(((AnswerCallbackQuery) sent.getLast()).getText().contains("устарела"));
            before = sent.size();
            reopened.consume(text(17, "/menu"), null);
            assertEquals(before, sent.size(), "Replay must not create another response");
            // Imported hall subscribers can lack both a public username and a private delivery address.
            try (var db = ru.itmo.nerc.vcb.db.DatabaseService.getInstance().openConnection(); var sql = db.createStatement()) {
                sql.execute("INSERT INTO user(id,role,subscription_group,private_chat_id) VALUES(946,'PARTICIPANT','C',0)");
                var moderator = ru.itmo.nerc.vcb.bot.user.UserContextService.getInstance().findContextForExistingUser(945);
                moderator.setGroup(null).setRole(ru.itmo.nerc.vcb.bot.user.UserRole.MODERATOR);
                var input = text(19, "/groupsclear").getMessage();
                new UserChatContext(input.getChat()).processCommand(moderator, input, new org.antlr.v4.runtime.misc.Pair<>("/groupsclear", ""));
                try (var rows = sql.executeQuery("SELECT count(*) FROM user WHERE subscription_group IS NOT NULL")) {
                    assertTrue(rows.next());
                    assertEquals(0, rows.getInt(1));
                }
                deleted[0] = false;
                reopened.consume(text(20, "/help"), null);
                var help = (SendMessage) sent.getLast();
                assertEquals("HTML", help.getParseMode());
                assertTrue(help.getText().contains("/pingtask"));
                assertTrue(help.getText().contains("/mygroup"));
                moderator.setRole(ru.itmo.nerc.vcb.bot.user.UserRole.UNKNOWN);
                reopened.consume(text(21, "/help"), null);
                assertTrue(((SendMessage) sent.getLast()).getText().contains("/authenticate"));
                assertFalse(((SendMessage) sent.getLast()).getText().contains("/mygroup"));
                reopened.consume(text(22, "/mygroup"), null);
                assertTrue(((SendMessage) sent.getLast()).getText().contains("Недостаточно прав"));
                moderator.setRole(ru.itmo.nerc.vcb.bot.user.UserRole.PARTICIPANT);
                reopened.consume(text(23, "/help"), null);
                assertTrue(((SendMessage) sent.getLast()).getText().contains("/mygroup"));
                assertFalse(((SendMessage) sent.getLast()).getText().contains("/pingtask"));
                reopened.consume(text(24, "/mygroup"), null);
                assertEquals("Вы не состоите ни в какой группе", ((SendMessage) sent.getLast()).getText());
                moderator.setGroup("C");
                for (int i = 0; i < 9; i++)
                    sql.execute("INSERT INTO user(id,username,role,subscription_group,private_chat_id) VALUES(" + (1000 + i) + ",'member" + i + "','PARTICIPANT','C',0)");
                sql.execute("INSERT INTO user(id,username,role,subscription_group,private_chat_id) VALUES(1009,'otherHall','PARTICIPANT','B',0)");
                reopened.consume(text(25, "/mygroup"), null);
                var myGroup = (SendMessage) sent.getLast();
                assertEquals(945L, Long.parseLong(myGroup.getChatId()));
                assertTrue(myGroup.getText().contains("Hall C"));
                assertTrue(myGroup.getText().contains("Участники группы (всего 9): @member0"));
                assertFalse(myGroup.getText().contains("otherHall"));
                var more = ((InlineKeyboardMarkup) myGroup.getReplyMarkup()).getKeyboard().stream().flatMap(List::stream).filter(b -> b.getText().equals("Следующие ›")).findFirst().orElseThrow().getCallbackData();
                reopened.consume(tap(26, 52, more), null);
                assertTrue(((EditMessageText) sent.getLast()).getText().contains("(всего 9): @member8"));
                reopened.consume(text(27, "/menu"), null);
                var mine = ((InlineKeyboardMarkup) ((SendMessage) sent.getLast()).getReplyMarkup()).getKeyboard().stream().flatMap(List::stream).filter(b -> b.getText().equals("Мой зал")).findFirst().orElseThrow().getCallbackData();
                reopened.consume(tap(28, 52, mine), null);
                assertEquals(myGroup.getText(), ((EditMessageText) sent.getLast()).getText());
                // Tracker replies arrive asynchronously, possibly after the bot restarts.
                reopened.prepareTrackerCommand(945, 29);
                var afterRestart = new PrivateScreens(telegram);
                afterRestart.showTracker(945, "Tasks", null, 29);
                assertInstanceOf(SendMessage.class, sent.getLast());
                before = sent.size();
                afterRestart.prepareTrackerCommand(945, 29);
                afterRestart.showTracker(945, "Tasks", null, 29);
                assertEquals(before, sent.size(), "Delivered command replay must not send another card");
                afterRestart.showTracker(945, "Task detail", null, 30);
                assertInstanceOf(EditMessageText.class, sent.getLast());
                afterRestart.prepareTrackerCommand(945, 31);
                afterRestart.prepareTrackerCommand(945, 32);
                afterRestart.showTracker(945, "First queued command", null, 31);
                assertInstanceOf(SendMessage.class, sent.getLast());
                afterRestart.showTracker(945, "Second queued command", null, 32);
                assertInstanceOf(SendMessage.class, sent.getLast());
                before = sent.size();
                afterRestart.showTracker(945, "Late callback", null, 30);
                assertEquals(before, sent.size());
                afterRestart.consume(text(33, "/menu"), null);
                assertInstanceOf(SendMessage.class, sent.getLast());
                before = sent.size();
                afterRestart.showTracker(945, "Late command", null, 32);
                assertEquals(before, sent.size());
                afterRestart.consume(tap(34, 51, "nav:home"), null);
                assertEquals(51, ((EditMessageText) sent.getLast()).getMessageId(), "Navigation must update the clicked old card");
                afterRestart.consume(text(35, "/menu"), null);
                afterRestart.prepareTrackerCallback(945, 36, 51);
                new PrivateScreens(telegram).showTracker(945, "Current task from old card", null, 36);
                assertEquals(51, ((EditMessageText) sent.getLast()).getMessageId());
                before = sent.size();
                afterRestart.showTracker(945, "Duplicate callback", null, 36);
                assertEquals(before, sent.size());
                afterRestart.prepareTrackerCallback(945, 37, 51);
                afterRestart.consume(text(38, "/menu"), null);
                before = sent.size();
                afterRestart.showTracker(945, "Delayed callback after newer command", null, 37);
                assertEquals(before, sent.size(), "Older callback must not take over a newer command");
                sql.execute("INSERT INTO task(id,chat_id,message_id,author_id,state,task,type,groups) VALUES(500,945,500,945,'ENABLED','Old hall check','check','C')");
                moderator.setRole(ru.itmo.nerc.vcb.bot.user.UserRole.MODERATOR);
                var oldView = HallScreenViews.view("task/500", 1, moderator, false, true);
                var oldAnswer = oldView.actions.stream().filter(a -> a.startsWith("answer/")).findFirst().orElseThrow();
                var oldMark = oldView.actions.stream().filter(a -> a.startsWith("mark/ok/")).findFirst().orElseThrow();
                // Simulate reloading an edited task without invoking the live broadcaster singleton.
                sql.execute("UPDATE task SET task='Corrected hall check', callback_revision=callback_revision+1 WHERE id=500");
                var cache = ru.itmo.nerc.vcb.bot.chat.task.service.TaskContextService.class.getDeclaredField("id2context");
                cache.setAccessible(true);
                ((java.util.Map<?, ?>) cache.get(ru.itmo.nerc.vcb.bot.chat.task.service.TaskContextService.getInstance())).remove(500L);
                var updatedView = HallScreenViews.view("task/500", 1, moderator, false, true);
                assertFalse(updatedView.actions.contains(oldAnswer));
                assertFalse(updatedView.actions.contains(oldMark));
                // A free-text prompt opened before the correction must not record a response.
                sql.execute("UPDATE private_screen SET page='" + oldAnswer + "' WHERE chat_id=945");
                afterRestart.consume(text(39, "stale comment"), null);
                assertTrue(((EditMessageText) sent.getLast()).getText().contains("Задание изменилось"));
                try (var rows = sql.executeQuery("SELECT count(*) FROM task_status_change WHERE task_id=500")) {
                    assertTrue(rows.next());
                    assertEquals(0, rows.getInt(1));
                }
                afterRestart.prepareTrackerCallback(945, 40, 51);
                deleted[0] = true;
                afterRestart.showTracker(945, "Deleted card recovery", null, 40);
                assertInstanceOf(SendMessage.class, sent.getLast());
                var event = ru.itmo.nerc.vcb.cfg.ConfigurationHolder.getConfigurationFromSingleton().getEvent();
                deleted[0] = false;
                verifyNativeGroupPicker(telegram, moderator, sent);
                var originalGroups = event.getGroups();
                try {
                    event.setGroups(java.util.stream.IntStream.rangeClosed(1, 10).mapToObj(i -> new ru.itmo.nerc.vcb.cfg.BotEventConfiguration.EventGroup("H" + i, "Hall " + i)).toList());
                    assertTrue(HallScreenViews.view("manage", 1, moderator, true, true).actions.contains("compose"));
                    assertTrue(HallScreenViews.view("manage", 1, moderator, false, true).actions.contains("compose"));
                    HallCompose.empty().withTitle("Check water").withGroups(List.of("H1")).save(945);
                    for (boolean trackerEnabled : List.of(false, true)) {
                        var publication = HallScreenViews.view("publish/0", 1, moderator, trackerEnabled, true);
                        assertTrue(publication.actions.contains("dispatch"));
                        assertTrue(publication.rows.stream().flatMap(List::stream).anyMatch(b -> b.getSwitchInlineQuery() != null));
                    }
                    assertTrue(HallScreenViews.view("publish/0", 1, moderator, true, true).actions.contains("manage"));
                    var secondPage = HallScreenViews.view("publish/8", 1, moderator, false, true);
                    assertTrue(secondPage.actions.contains("select-all"));
                    sql.execute("UPDATE private_screen SET page='publish/8',revision=1 WHERE chat_id=945");
                    deleted[0] = false;
                    afterRestart.consume(tap(41, 52, "nav:1:select-all"), null);
                    assertEquals(10, HallCompose.load(945).groups().size());
                    assertEquals("Check water", HallCompose.load(945).title());
                    var allSelected = (EditMessageText) sent.getLast();
                    var toggle = allSelected.getReplyMarkup().getKeyboard().stream().flatMap(List::stream).filter(b -> b.getText().equals("✓ Hall 10")).findFirst().orElseThrow().getCallbackData();
                    afterRestart.consume(tap(42, 52, toggle), null);
                    assertEquals(9, HallCompose.load(945).groups().size());
                    assertFalse(HallCompose.load(945).groups().contains("H10"));
                } finally {
                    event.setGroups(originalGroups);
                }
            }
        } finally {
            if (old == null) System.clearProperty("bot.configuration.file");
            else System.setProperty("bot.configuration.file", old);
        }
    }

    private void verifyNativeGroupPicker(TelegramClient client, ru.itmo.nerc.vcb.bot.user.UserContext user, List<Object> sent) throws Exception {
        var singleton = ru.itmo.nerc.vcb.bot.TelegramBot.class.getDeclaredField("instance");
        singleton.setAccessible(true);
        var previous = singleton.get(null);
        var bot = new ru.itmo.nerc.vcb.bot.TelegramBot(client);
        try {
            singleton.set(null, bot);
            var request = text(50, "/join").getMessage();
            var context = new UserChatContext(request.getChat());
            user.setGroup(null);
            assertThrows(ru.itmo.nerc.vcb.bot.chat.ex.PendingAddedException.class, () -> context.subscribeToGroup(user, request, ""));
            assertTrue(context.onUpdateReceived(tap(51, 51, "group C")));
            assertNull(user.getGroup(), "An older keyboard cannot choose the hall for an active /join");
            assertTrue(((AnswerCallbackQuery) sent.getLast()).getText().contains("/join"));
            assertTrue(context.onUpdateReceived(tap(52, 52, "group C")));
            assertEquals("C", user.getGroup());
            assertTrue(context.pendings.isEmpty());
            assertTrue(context.onUpdateReceived(tap(53, 52, "group C")));
            assertTrue(((AnswerCallbackQuery) sent.getLast()).getText().contains("/join"));
        } finally {
            bot.close();
            singleton.set(null, previous);
        }
    }
}
