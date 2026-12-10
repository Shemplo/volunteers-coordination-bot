package ru.itmo.nerc.vcb.bot.tracker;

import java.sql.DriverManager;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import ru.itmo.nerc.vcb.cfg.BotEventConfiguration;
import ru.itmo.nerc.vcb.cfg.BotEventConfiguration.EventGroup;

import static org.junit.jupiter.api.Assertions.*;

class TestHallDispatch {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "a".repeat(64);

    @Test
    void enqueuesWholePublicationOnceAndRejectsChangedOrUnreachableRecipients() throws Exception {
        var event = new BotEventConfiguration();
        event.setGroups(List.of(new EventGroup("A", "Hall A"), new EventGroup("B", "Hall B"), new EventGroup("C", "Hall C")));
        try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var q = db.createStatement()) {
            q.execute("CREATE TABLE task(id INTEGER PRIMARY KEY,chat_id INTEGER,message_thread_id INTEGER,message_id INTEGER,author_id INTEGER,state TEXT,task TEXT,type TEXT,groups TEXT,UNIQUE(chat_id,message_id))");
            q.execute("CREATE TABLE chat_meta_information(chat_id INTEGER,message_thread_id INTEGER,information_key TEXT,value TEXT)");
            q.execute("CREATE TABLE user(id INTEGER,private_chat_id INTEGER,role TEXT,subscription_group TEXT)");
            q.execute("INSERT INTO chat_meta_information VALUES(-42,17,'ZGVmYXVsdCBncm91cHM=','A,B'),(23,0,'ZGVmYXVsdCBncm91cHM=','C')");
            q.execute("INSERT INTO user VALUES(25,25,'PARTICIPANT','A'),(26,26,'UNKNOWN','B')");
            HallDispatch.install(db);
            var request = new HallDispatch.Request(KEY, "question", "Есть кабель?", List.of("A", "B"));
            long id = HallDispatch.enqueue(db, event, request);
            assertEquals(id, HallDispatch.enqueue(db, event, request));
            assertThrows(HallDispatch.KeyConflict.class, () -> HallDispatch.enqueue(db, event, new HallDispatch.Request(KEY, "task", "Нужен кабель", List.of("A"))));
            assertThrows(IllegalArgumentException.class, () -> HallDispatch.enqueue(db, event, new HallDispatch.Request("b".repeat(64), "question", "Есть кабель?", List.of("A", "C"))));
            try (var rows = q.executeQuery("SELECT count(*),groups,chat_id FROM task")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
                assertEquals("A,B", rows.getString(2));
                assertEquals(0, rows.getInt(3));
            }
            try (var rows = q.executeQuery("SELECT chat_id,message_thread_id,count(*) FROM tracker_hall_delivery GROUP BY 1,2 ORDER BY 1")) {
                assertTrue(rows.next());
                assertEquals(-42, rows.getLong(1));
                assertEquals(17, rows.getInt(2));
                assertEquals(2, rows.getInt(3));
                assertTrue(rows.next());
                assertEquals(25, rows.getLong(1));
                assertEquals(1, rows.getInt(3));
                assertFalse(rows.next());
            }
            var nativeCheck = new HallDispatch.Request("bot:51:7", "check", "Проверка", List.of("A", "B"));
            long nativeId = HallDispatch.enqueue(db, event, nativeCheck, 51);
            assertEquals(nativeId, HallDispatch.enqueue(db, event, nativeCheck, 51));
            try (var rows = q.executeQuery("SELECT t.author_id,t.type,d.chat_id,d.message_thread_id,d.hall FROM task t JOIN tracker_hall_delivery d ON d.task_id=t.id WHERE t.author_id=51 ORDER BY d.hall")) {
                for (String hall : nativeCheck.halls()) {
                    assertTrue(rows.next());
                    assertEquals(51, rows.getLong(1));
                    assertEquals("check", rows.getString(2));
                    assertEquals(-42, rows.getLong(3));
                    assertEquals(17, rows.getInt(4));
                    assertEquals(hall, rows.getString(5));
                }
                assertFalse(rows.next());
            }
            q.execute("INSERT INTO user VALUES(27,27,'PARTICIPANT','C')");
            var missing = assertThrows(IllegalArgumentException.class, () -> HallDispatch.enqueue(db, event, new HallDispatch.Request("bot:51:8", "task", "Проверить", List.of("A", "C")), 51));
            assertTrue(missing.getMessage().contains("C"));
            try (var rows = q.executeQuery("SELECT COUNT(*) FROM task")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        }
    }

    @Test
    void validatesRequestBeforePublication() throws Exception {
        String valid = """
                {"key":"%s","type":"task","title":" Подключить экран ","halls":["B","A"]}
                """.formatted(KEY);
        var req = HallDispatch.Request.parse(JSON.readTree(valid));
        assertEquals("Подключить экран", req.title());
        assertEquals(List.of("A", "B"), req.halls());
        assertEquals("check", HallDispatch.Request.parse(JSON.readTree(valid.replace("task", "check"))).type());
        for (String invalid : List.of(valid.replace("task", "invalid"), valid.replace(KEY, "test"), valid.replace("\"B\",\"A\"", "\"B\",\"B\""), valid.replace("\"B\",\"A\"", ""))) {
            assertThrows(IllegalArgumentException.class, () -> HallDispatch.Request.parse(JSON.readTree(invalid)));
        }
    }
}
