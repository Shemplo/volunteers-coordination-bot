package ru.itmo.nerc.vcb;

import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.longpolling.util.DefaultGetUpdatesGenerator;

import static org.junit.jupiter.api.Assertions.*;

class TestPollingClient {
    @Test
    void readDeadlineCoversEntireTelegramPollAndReusesActionConnections() {
        var actions = new OkHttpClient();
        var poll = RunVolunteersCoordinationBot.pollingClient(actions);
        long serverWait = TimeUnit.SECONDS.toMillis(new DefaultGetUpdatesGenerator().apply(0).getTimeout());
        assertTrue(poll.readTimeoutMillis() > serverWait);
        assertTrue(actions.readTimeoutMillis() < serverWait);
        assertSame(actions.connectionPool(), poll.connectionPool());
    }
}
