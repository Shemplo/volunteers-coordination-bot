package ru.itmo.nerc.vcb.bot;

import java.io.IOException;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.longpolling.util.LongPollingSingleThreadUpdateConsumer;
import org.telegram.telegrambots.meta.api.methods.AnswerInlineQuery;
import org.telegram.telegrambots.meta.api.methods.groupadministration.GetChatMember;
import org.telegram.telegrambots.meta.api.methods.reactions.SetMessageReaction;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage.SendMessageBuilder;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.DeleteMessage;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText.EditMessageTextBuilder;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.chatmember.ChatMember;
import org.telegram.telegrambots.meta.api.objects.inlinequery.InlineQuery;
import org.telegram.telegrambots.meta.api.objects.inlinequery.result.InlineQueryResult;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.reactions.ReactionTypeEmoji;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import ru.itmo.nerc.vcb.bot.chat.PrivateScreens;
import ru.itmo.nerc.vcb.bot.chat.service.ChatContextService;
import ru.itmo.nerc.vcb.bot.tracker.TrackerBridge;
import ru.itmo.nerc.vcb.bot.tracker.HallDispatch;
import ru.itmo.nerc.vcb.cfg.ConfigurationHolder;
import ru.itmo.nerc.vcb.client.HttpClientHolder;
import ru.itmo.nerc.vcb.utils.thread.ThreadsPool;

@Slf4j
public class TelegramBot implements LongPollingSingleThreadUpdateConsumer {

    private static volatile TelegramBot instance;

    public static TelegramBot getInstance() {
        if (instance == null) {
            synchronized (TelegramBot.class) {
                if (instance == null) {
                    final var configuration = ConfigurationHolder.getConfigurationFromSingleton();

                    final var botToken = configuration.getCredentials().getToken();
                    final var telegramClient = new OkHttpTelegramClient(HttpClientHolder.getInstance(), botToken);

                    instance = new TelegramBot(telegramClient);
                }
            }
        }

        return instance;
    }

    private final ChatContextService chatContextService = ChatContextService.getInstance();
    private final InlineQueryProcessor inlineQueryProcessor = InlineQueryProcessor.getInstance();

    @Getter
    private final TelegramClient telegramClient;

    private final TrackerBridge trackerBridge;
    private final PrivateScreens privateScreens;
    private final HallDispatch halls;

    @SuppressWarnings("unused")
    private final ThreadsPool threadsPool;

    public TelegramBot(TelegramClient telegramClient) {
        this.telegramClient = telegramClient;
        halls = startHallDispatch(telegramClient);
        this.privateScreens = new PrivateScreens(telegramClient, halls);
        trackerBridge = startTrackerBridge(telegramClient, halls);

        // TODO Shutdown it gracefully (but actually it's a daemon)
        threadsPool = new ThreadsPool(1, 32, "iq-processor-", () -> inlineQueryProcessor);
    }

    private static HallDispatch startHallDispatch(TelegramClient client) {
        try {
            return new HallDispatch(client);
        } catch (SQLException e) {
            log.error("Cannot initialize the hall delivery queue", e);
            return null;
        }
    }

    private static TrackerBridge startTrackerBridge(TelegramClient client, HallDispatch halls) {
        try {
            return TrackerBridge.fromEnvironment(client, halls);
        } catch (IOException | IllegalArgumentException e) {
            // Invalid configuration can include credentials in exception messages.
            log.error("Tracker integration disabled at startup ({}). Native bot commands remain available.", e.getClass().getSimpleName());
            return null;
        }
    }

    public boolean hasPersonalAssignments() {
        return trackerBridge != null;
    }

    public void close() {
        if (trackerBridge != null) {
            trackerBridge.close();
        }
        if (halls != null) halls.close();
    }

    @Override
    public void consume(Update update) {
        log.info("Received update {}", update.getUpdateId());

        try {
            var messageText = update.hasMessage() ? update.getMessage().getText() : null;
            boolean legacyCommand = messageText != null && messageText.strip().matches("/(?:start|help|mygroup)(?:@\\w+)?");
            if (!legacyCommand && privateScreens.consume(update, trackerBridge)) {
                return;
            }
            if (TrackerBridge.consume(update, telegramClient, trackerBridge)) {
                return;
            }
            if (update.hasInlineQuery()) {
                // This will process updates asynchronously
                inlineQueryProcessor.addInlineQueryToQueue(update);

                //inlineQueryProcessor.onUpdateReceived (update);
            } else if (update.hasCallbackQuery()) {
                final var maybeMessage = update.getCallbackQuery().getMessage();
                if (!(maybeMessage instanceof Message)) {
                    return;
                }

                final var message = (Message) maybeMessage;
                final var context = chatContextService.findContextForChat(message.getChat(), message.getMessageThreadId());

                if (context != null) {
                    context.onUpdateReceived(update);
                }
            } else if (update.hasMessage()) {
                final var chat = update.getMessage().getChat();
                final var context = chatContextService.findContextForChat(chat, update.getMessage().getMessageThreadId());

                if (context != null) {
                    context.onUpdateReceived(update);
                }
            }
        } catch (TelegramApiException tapie) {
            tapie.printStackTrace();
        }
    }

    public void deleteMessage(Message message) throws TelegramApiException {
        telegramClient.executeAsync(DeleteMessage.builder().messageId(message.getMessageId()).chatId(message.getChatId()).build());
    }

    public ChatMember getChatMember(long chatId, long userId) throws TelegramApiException {
        return telegramClient.execute(GetChatMember.builder().chatId(chatId).userId(userId).build());
    }

    public Message sendMessage(long chatId, Consumer<SendMessageBuilder<?, ?>> configurer) throws TelegramApiException {
        return sendMessage(chatId, null, configurer);
    }

    public Message sendMessage(long chatId, Integer messageThreadId, Consumer<SendMessageBuilder<?, ?>> configurer) throws TelegramApiException {
        final var message = SendMessage.builder().chatId(chatId).messageThreadId(messageThreadId).parseMode("HTML");

        configurer.accept(message);
        return telegramClient.execute(message.build());
    }

    public void sendMessageEdit(long chatId, int messageId, Consumer<EditMessageTextBuilder<?, ?>> configurer) throws TelegramApiException {
        final var message = EditMessageText.builder().chatId(chatId).messageId(messageId).parseMode("HTML");

        configurer.accept(message);
        telegramClient.executeAsync(message.build());
    }

    public Message sendReplyMessage(Message replyTo, Consumer<SendMessageBuilder<?, ?>> configurer) throws TelegramApiException {
        return sendReplyMessage(replyTo.getChatId(), replyTo.getMessageId(), replyTo.getMessageThreadId(), configurer);
    }

    public Message sendReplyMessage(long chatId, int messageId, Integer messageThreadId, Consumer<SendMessageBuilder<?, ?>> configurer) throws TelegramApiException {
        final var message = SendMessage.builder().chatId(chatId).messageThreadId(messageThreadId).replyToMessageId(messageId).parseMode("HTML");

        configurer.accept(message);
        return telegramClient.execute(message.build());
    }

    public boolean sendInlineQueryResult(InlineQuery query, Collection<? extends InlineQueryResult> results) throws TelegramApiException {
        return telegramClient.execute(AnswerInlineQuery.builder().inlineQueryId(query.getId()).results(results).build());
    }

    public void setReactionOnMessage(Message message, String emoji) throws TelegramApiException {
        telegramClient.executeAsync(SetMessageReaction.builder().chatId(message.getChatId()).messageId(message.getMessageId()).reactionTypes(List.of(
                ReactionTypeEmoji.builder().emoji(emoji).build()
        )).build());
    }

}
