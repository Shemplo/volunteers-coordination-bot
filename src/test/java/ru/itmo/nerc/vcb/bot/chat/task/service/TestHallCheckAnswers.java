package ru.itmo.nerc.vcb.bot.chat.task.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TestHallCheckAnswers {

    private Connection db;

    @BeforeEach
    void open() throws SQLException {
        db = DriverManager.getConnection("jdbc:sqlite::memory:");
        try (var sql = db.createStatement()) {
            sql.execute("CREATE TABLE task (id INTEGER PRIMARY KEY, groups TEXT, type TEXT, state TEXT, chat_id INTEGER DEFAULT -1)");
            sql.execute("CREATE TABLE user (id INTEGER PRIMARY KEY, subscription_group TEXT, role TEXT)");
            sql.execute("""
                    CREATE TABLE task_status_change (
                        id INTEGER PRIMARY KEY, task_id INTEGER, subscription_group TEXT, content TEXT, author_id INTEGER,
                        change_date INTEGER, chat_id INTEGER, message_id INTEGER, answer_ref TEXT, UNIQUE(task_id, answer_ref)
                    )
                    """);
            sql.execute("INSERT INTO task(id,groups,type,state) VALUES (1,'A,B','check','ENABLED')");
            sql.execute("INSERT INTO user VALUES (1,'A','PARTICIPANT'),(2,'B','PARTICIPANT'),(3,'C','PARTICIPANT'),(4,'A','UNKNOWN')");
        }
    }

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    @Test
    void previewAndReplayedButtonCannotOverwriteCorrection() throws SQLException {
        assertThat(preview(1, "A")).isTrue();
        assertThat(preview(1, "A")).isFalse();
        assertThat(answer(1, "A", "Wait", "callback:1")).isTrue();
        assertThat(answer(1, "A", "OK", "callback:2")).isTrue();
        assertThat(answer(2, "B", "Fail", "callback:3")).isTrue();
        assertThat(answer(1, "A", "Wait", "callback:1")).isFalse();
        assertThat(preview(1, "A")).isFalse();
        assertThat(history("A")).containsExactly("noticed", "Wait", "OK");
        assertThat(history("B")).containsExactly("Fail");
    }

    @Test
    void incompleteLegacyWritesPermitFirstPreviewAndAnswer() throws SQLException {
        try (var sql = db.createStatement()) {
            sql.execute("INSERT INTO task_status_change(task_id,subscription_group,content) VALUES (1,'A',NULL),(1,'A','  ')");
        }
        assertThat(preview(1, "A")).isTrue();
        assertThat(answer(1, "A", "OK", "callback:1")).isTrue();
        assertThat(history("A")).containsExactly(null, "  ", "noticed", "OK");
    }

    @Test
    void onlyTargetedActiveParticipantsCanRecordWhileCheckIsOpen() throws SQLException {
        assertThat(preview(3, "C")).isFalse();
        assertThat(answer(3, "C", "OK", "callback:1")).isFalse();
        assertThat(answer(3, "A", "OK", "callback:2")).isFalse();
        assertThat(preview(4, "A")).isFalse();
        assertThat(answer(4, "A", "OK", "callback:3")).isFalse();
        try (var sql = db.createStatement()) {
            for (var state : List.of("DISABLED", "FINALIZED", "CANCELLED")) {
                sql.execute("UPDATE task SET state='" + state + "'");
                assertThat(answer(1, "A", "OK", "callback:4")).isFalse();
                assertThat(preview(1, "A")).isFalse();
            }
        }
        assertThat(history("A")).isEmpty();
        assertThat(history("C")).isEmpty();
    }

    @Test
    void trackerQuestionsAndTasksRejectOtherHallsEvenForInlinePreview() throws SQLException {
        for (String type : List.of("question", "task")) {
            try (var sql = db.createStatement()) {
                sql.execute("UPDATE task SET chat_id=0,type='" + type + "'");
            }
            assertThat(preview(3, "C")).isFalse();
            assertThat(answer(3, "C", "Чужой ответ", "callback:other")).isFalse();
            assertThat(answer(1, "A", "Ответ", "callback:" + type)).isTrue();
        }
    }

    @Test
    void topicAnswerUsesItsHallAndKeepsActorMembership() throws SQLException {
        assertThat(TaskStatusChangeService.record(db, 1, "OK", 1, "B", -22L, 7, "message:-22:7:B", true)).isTrue();
        assertThat(TaskStatusChangeService.record(db, 1, "OK", 1, "B", -22L, 7, "message:-22:7:B", true)).isFalse();
        assertThat(TaskStatusChangeService.record(db, 1, "OK", 1, "C", -22L, 7, "message:-22:7:C", true)).isFalse();
        assertThat(history("B")).containsExactly("OK");
        assertThat(history("A")).isEmpty();
        assertThat(answer(1, "A", "Wait", "personal")).isTrue();
    }

    private boolean preview(long user, String hall) throws SQLException {
        return TaskStatusChangeService.record(db, 1, "noticed", user, hall, null, null, null);
    }

    private boolean answer(long user, String hall, String text, String ref) throws SQLException {
        return TaskStatusChangeService.record(db, 1, text, user, hall, 100L, 10, ref);
    }

    private List<String> history(String hall) throws SQLException {
        try (var sql = db.prepareStatement("SELECT content FROM task_status_change WHERE subscription_group=? ORDER BY id")) {
            sql.setString(1, hall);
            final var history = new ArrayList<String>();
            try (var rows = sql.executeQuery()) {
                while (rows.next()) {
                    history.add(rows.getString(1));
                }
            }
            return history;
        }
    }

}
