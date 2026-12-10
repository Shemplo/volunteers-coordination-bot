package ru.itmo.nerc.vcb.bot.chat.service;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import ru.itmo.nerc.vcb.bot.chat.ChatMetaInformation;
import ru.itmo.nerc.vcb.db.DatabaseService;

@Slf4j
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public class ChatMetaInformationService {

    private static volatile ChatMetaInformationService instance;

    public static ChatMetaInformationService getInstance() {
        if (instance == null) {
            synchronized (ChatMetaInformationService.class) {
                if (instance == null) {
                    instance = new ChatMetaInformationService();
                }
            }
        }

        return instance;
    }

    private final Map<MetaInformationKey, ChatMetaInformation> key2metaInf = new ConcurrentHashMap<>();

    private record MetaInformationKey(long chatId, Integer messageThreadId, String key) {

    }

    public ChatMetaInformation findOrCreateByChatAndKey(long chatId, Integer messageThreadId, String key) {
        return key2metaInf.computeIfAbsent(new MetaInformationKey(chatId, messageThreadId, key), __ -> {
            return DatabaseService.getInstance().mapWrappedOrNull(connection -> {
                try (final var selectStatement = connection.prepareStatement("SELECT * FROM chat_meta_information WHERE chat_id = ? AND information_key = ? AND message_thread_id = ?")) {
                    int i = 1;
                    selectStatement.setLong(i++, chatId);
                    selectStatement.setString(i++, Base64.getEncoder().encodeToString(key.getBytes()));
                    selectStatement.setInt(i++, messageThreadId == null ? 0 : messageThreadId);

                    try (final var queryResult = selectStatement.executeQuery()) {
                        return queryResult.next() ? new ChatMetaInformation(queryResult) : new ChatMetaInformation(chatId, messageThreadId, key);
                    }
                }
            });
        });
    }

    public String valueForChat(long chatId, Integer thread, String key) {
        return DatabaseService.getInstance().mapWrappedOrNull(connection -> {
            try (var query = connection.prepareStatement("SELECT value FROM chat_meta_information WHERE chat_id=? AND message_thread_id=? AND information_key=?")) {
                query.setLong(1, chatId);
                query.setInt(2, thread == null ? 0 : thread);
                query.setString(3, Base64.getEncoder().encodeToString(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                try (var row = query.executeQuery()) {
                    return row.next() ? row.getString(1) : null;
                }
            }
        });
    }

    public List<ChatMetaInformation> findByKey(String key) {
        // We can't just filter values from `key2metaInf` because it's cache and can be not fulfilled
        return DatabaseService.getInstance().mapWrappedOrNull(connection -> {
            try (final var selectStatement = connection.prepareStatement("SELECT * FROM chat_meta_information WHERE information_key = ?")) {
                int i = 1;
                selectStatement.setString(i++, Base64.getEncoder().encodeToString(key.getBytes()));

                final var entries = new ArrayList<ChatMetaInformation>();
                try (final var queryResult = selectStatement.executeQuery()) {
                    while (queryResult.next()) {
                        entries.add(new ChatMetaInformation(queryResult));
                    }
                }

                return entries;
            }
        });
    }

}
