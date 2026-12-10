package ru.itmo.nerc.vcb.bot.chat.task;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.itmo.nerc.vcb.bot.chat.ex.CommandProcessingException;
import ru.itmo.nerc.vcb.bot.chat.task.utils.TaskCallbacks;
import ru.itmo.nerc.vcb.db.DatabaseService;
import static org.junit.jupiter.api.Assertions.*;

class TestLifecycleButtons {
    @Test
    void staleLifecycleAndAnswerButtonsFailAfterChangesAndRestart(@TempDir Path temp) throws Exception {
        var config = temp.resolve("bot.yml");
        Files.writeString(config, "database:\n  filename: '" + temp.resolve("bot.sqlite") + "'\nevent:\n  name: Test\n  groups: [{shortName: A, displayName: Hall A}]\n");
        var old = System.getProperty("bot.configuration.file");
        var cfgField = ru.itmo.nerc.vcb.cfg.ConfigurationHolder.class.getDeclaredField("instance");
        var dbField = DatabaseService.class.getDeclaredField("instance");
        cfgField.setAccessible(true);
        dbField.setAccessible(true);
        Object oldConfig = cfgField.get(null), oldDatabase = dbField.get(null);
        cfgField.set(null, null);
        dbField.set(null, null);
        System.setProperty("bot.configuration.file", config.toString());
        try (var db = DatabaseService.getInstance().openConnection(); var sql = db.createStatement()) {
            sql.execute("INSERT INTO user(id,username,role,subscription_group,private_chat_id) VALUES(1,'moderator','MODERATOR','A',1),(2,'participant','PARTICIPANT','A',2)");
            sql.execute("INSERT INTO task(id,chat_id,message_id,author_id,state,task,type,groups) VALUES(901,1,1,1,'ENABLED','Old','check','A')");
            TaskContext task;
            try (var row = sql.executeQuery("SELECT * FROM task WHERE id=901")) {
                assertTrue(row.next());
                task = new TaskContext(row) {
                    @Override
                    public void updateMessage() {
                    }
                };
            }
            sql.execute("INSERT INTO chat_meta_information(chat_id,message_thread_id,information_key,value) VALUES(-2145,46,'ZGVmYXVsdCBncm91cHM=','A')");
            for (var operation : List.of("/activationtask", "/finallizationtask", "/cancellationtask")) {
                var button = TaskCallbacks.data(operation, task, null);
                var argument = button.substring(button.indexOf(' ') + 1);
                assertEquals("id 901", TaskCallbacks.checkedArgument(task, argument, false));
                task.setState(null, TaskState.DISABLED);
                assertThrows(CommandProcessingException.class, () -> TaskCallbacks.checkedArgument(task, argument, false));
                task.setState(null, TaskState.ENABLED);
                assertThrows(CommandProcessingException.class, () -> TaskCallbacks.checkedArgument(task, argument, false));
            }
            assertThrows(CommandProcessingException.class, () -> TaskCallbacks.checkedArgument(task, "id 901", false));
            var answer = TaskCallbacks.data("/answertask", task, TaskContext.STATE_CHECK_OK);
            var argument = answer.substring(answer.indexOf(' ') + 1);
            assertEquals("id 901; answer ✅ OK", TaskCallbacks.checkedArgument(task, argument, true));
            task.editDetails("Changed", TaskContext.TYPE_TASK, List.of("A"));
            assertThrows(CommandProcessingException.class, () -> TaskCallbacks.checkedArgument(task, argument, true));
            var revised = TaskCallbacks.data("/answertask", task, TaskContext.STATE_DONE);
            try (var row = sql.executeQuery("SELECT * FROM task WHERE id=901")) {
                assertTrue(row.next());
                var restored = new TaskContext(row);
                var largest = new TaskContext(row) {
                    @Override
                    public long getId() {
                        return Long.MAX_VALUE;
                    }

                    @Override
                    public long getCallbackRevision() {
                        return Long.MAX_VALUE;
                    }
                };
                for (String command : List.of("/activationtask", "/finallizationtask", "/cancellationtask", "/answertask")) {
                    var data = TaskCallbacks.data(command, largest, command.equals("/answertask") ? TaskContext.STATE_DONE : null);
                    assertTrue(data.getBytes(StandardCharsets.UTF_8).length <= 64, data);
                }
                var methods = new java.util.ArrayList<Object>();
                var client = (org.telegram.telegrambots.meta.generics.TelegramClient) java.lang.reflect.Proxy.newProxyInstance(
                        getClass().getClassLoader(), new Class<?>[]{org.telegram.telegrambots.meta.generics.TelegramClient.class}, (proxy, method, args) -> {
                            methods.add(args[0]);
                            if (args[0] instanceof org.telegram.telegrambots.meta.api.methods.send.SendMessage)
                                throw new org.telegram.telegrambots.meta.exceptions.TelegramApiException("test send failed");
                            return java.util.concurrent.CompletableFuture.completedFuture(true);
                        });
                var botField = ru.itmo.nerc.vcb.bot.TelegramBot.class.getDeclaredField("instance");
                botField.setAccessible(true);
                Object oldBot = botField.get(null);
                var bot = new ru.itmo.nerc.vcb.bot.TelegramBot(client);
                botField.set(null, bot);
                try {
                    var copy = new org.telegram.telegrambots.meta.api.objects.message.Message();
                    copy.setChat(new org.telegram.telegrambots.meta.api.objects.chat.Chat(2L, "private"));
                    copy.setMessageId(99);
                    restored.refreshClickedMessage(copy, "A");
                    assertEquals(1, methods.size(), "Stale card refresh must not notify other subscribers");
                    var edit = assertInstanceOf(org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText.class, methods.getFirst());
                    assertEquals("2", edit.getChatId());
                    assertEquals(99, edit.getMessageId());
                    assertTrue(edit.getText().contains("Changed"));
                    restored.refreshClickedMessage(copy, "not-targeted");
                    assertEquals(1, methods.size(), "No other hall's data may be exposed");
                    copy.setChat(new org.telegram.telegrambots.meta.api.objects.chat.Chat(-2145L, "supergroup"));
                    copy.setMessageThreadId(45);
                    restored.refreshClickedMessage(copy, "A");
                    assertEquals(1, methods.size(), "Unbound shared chat must not receive personal hall data");
                    copy.setMessageThreadId(46);
                    restored.refreshClickedMessage(copy, "other-hall");
                    assertEquals(2, methods.size(), "Topic refresh uses its own binding");

                    var context = new ru.itmo.nerc.vcb.bot.chat.GroupChatContext(copy.getChat(), 45);
                    var drafts = ru.itmo.nerc.vcb.bot.chat.CommonChatContext.class.getDeclaredField("drafts");
                    drafts.setAccessible(true);
                    @SuppressWarnings("unchecked") var saved = (java.util.Map<Long, TaskDraft>) drafts.get(context);
                    saved.put(1L, new TaskDraft("test", "Draft text", List.of("A"), copy));
                    var mod = ru.itmo.nerc.vcb.bot.user.UserContextService.getInstance().findContextForExistingUser(1L);
                    var publish = new org.antlr.v4.runtime.misc.Pair<>("/publishdraft", "question");
                    assertThrows(CommandProcessingException.class, () -> context.processCommand(mod, copy, publish));
                    assertSame(copy, saved.get(1L).message(), "A rejected Telegram send must leave the draft available for retry");
                } finally {
                    bot.close();
                    botField.set(null, oldBot);
                }
                assertEquals(task.getCallbackRevision(), restored.getCallbackRevision());
                assertEquals("id 901; answer ✅ Выполнили", TaskCallbacks.checkedArgument(restored, revised.substring(revised.indexOf(' ') + 1), true));
                assertThrows(CommandProcessingException.class, () -> TaskCallbacks.checkedArgument(restored, argument, true));
            }
            assertTrue(revised.getBytes(StandardCharsets.UTF_8).length <= 64);
        } finally {
            cfgField.set(null, oldConfig);
            dbField.set(null, oldDatabase);
            if (old == null) System.clearProperty("bot.configuration.file");
            else System.setProperty("bot.configuration.file", old);
        }
    }
}
