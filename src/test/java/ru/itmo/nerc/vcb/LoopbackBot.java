package ru.itmo.nerc.vcb;

import org.telegram.telegrambots.meta.TelegramUrl;

/** Run only in a fresh test JVM. The SDK shares this address between polling and outbound methods. */
public class LoopbackBot {
    public static void main(String[] args) {
        TelegramUrl.DEFAULT_URL.setSchema("http");
        TelegramUrl.DEFAULT_URL.setHost("127.0.0.1");
        TelegramUrl.DEFAULT_URL.setPort(Integer.parseInt(args[0]));
        RunVolunteersCoordinationBot.main();
    }
}
