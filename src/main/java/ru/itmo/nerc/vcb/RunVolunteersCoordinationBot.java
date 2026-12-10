package ru.itmo.nerc.vcb;

import java.sql.SQLException;
import java.time.Duration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.telegram.telegrambots.longpolling.TelegramBotsLongPollingApplication;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;

import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import ru.itmo.nerc.vcb.bot.TelegramBot;
import ru.itmo.nerc.vcb.cfg.ConfigurationHolder;
import ru.itmo.nerc.vcb.client.HttpClientHolder;
import ru.itmo.nerc.vcb.db.DatabaseService;

@Slf4j
public class RunVolunteersCoordinationBot {

    static OkHttpClient pollingClient(OkHttpClient client) {
        // Telegram holds an idle getUpdates request for up to 50 seconds.
        return client.newBuilder().readTimeout(Duration.ofSeconds(65)).build();
    }

    @SuppressWarnings("resource")
    public static void main(String... args) {
        try {
            DatabaseService.getInstance();
        } catch (RuntimeException re) {
            if (re.getCause() instanceof SQLException sqle) {
                log.error("Failed to initialize database", sqle);
                System.exit(1);
            }
        }

        log.info("Starting VC bot...");
        final var configuration = ConfigurationHolder.getConfigurationFromSingleton();
        final var botToken = configuration.getCredentials().getToken();

        try {
            final var application = new TelegramBotsLongPollingApplication(ObjectMapper::new, () -> pollingClient(HttpClientHolder.getInstance()));
            final var bot = TelegramBot.getInstance();
            try {
                application.registerBot(botToken, bot);
            } catch (Exception e) {
                bot.close();
                throw e;
            }

            log.info("Starting VC bot... DONE");
        } catch (TelegramApiException tapie) {
            log.error("Failed to start VC bot", tapie);
        } catch (Exception e) {
            log.error("Failed to start VC bot", e);
        }
    }

}
