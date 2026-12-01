package com.wxn.chatbot.openbot;

import com.wxn.chatbot.message.document.Message;
import com.wxn.chatbot.message.repository.MessageRepository;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.regex.Pattern;
import org.bson.types.ObjectId;
import org.springframework.data.domain.PageRequest;

final class ConversationTopicCache {

    private static final Duration LIFETIME = Duration.ofMinutes(30);
    private static final int MAX_CONVERSATIONS = 512;
    private static final int MAX_TOPIC_LENGTH = 300;
    private static final Pattern FOLLOW_UP = Pattern.compile(
        "^(?:(?:e\\s+)?(?:quanto custa|quanto tempo leva|como funciona|qual o prazo|e aí)[?!. ]*$|" +
            "(?:e\\s+)?(?:isso|nesse caso|nesse serviço|esse serviço|essa solução)\\b)",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private static final Pattern COURTESY = Pattern.compile(
        "^(?:oi|olá|ola|bom dia|boa tarde|boa noite|ok|sim|não|nao|obrigad[oa]|valeu|entendi|certo)[?!. ]*$",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private final LinkedHashMap<ObjectId, Topic> topics = new LinkedHashMap<>(16, 0.75f, true);

    static boolean isFollowUp(String text) {
        return FOLLOW_UP.matcher(text.strip().toLowerCase(Locale.ROOT)).find();
    }

    String topicBefore(Message current, String text, MessageRepository repository) {
        if (!isFollowUp(text)) {
            if (isTopic(text)) {
                remember(current.getConversationId(), current.getCreatedAt(), text);
            }
            return "";
        }
        Topic cached = cached(current.getConversationId());
        if (cached != null && eligibleBefore(cached.at(), current.getCreatedAt())) {
            return cached.text();
        }
        var previous = repository.findByConversationIdOrderByCreatedAtDesc(
            current.getConversationId(),
            PageRequest.of(0, 12)
        );
        for (Message turn : previous) {
            if (
                !"INBOUND".equals(turn.getDirection()) ||
                !eligibleBefore(turn.getCreatedAt(), current.getCreatedAt()) ||
                turn.getContent() == null ||
                !(turn.getContent().get("text") instanceof String prior) ||
                !isTopic(prior)
            ) {
                continue;
            }
            remember(current.getConversationId(), turn.getCreatedAt(), prior);
            return limited(prior);
        }
        return "";
    }

    private static boolean isTopic(String text) {
        return !text.isBlank() && !isFollowUp(text) && !COURTESY.matcher(text.strip()).matches();
    }

    private static boolean eligibleBefore(OffsetDateTime candidate, OffsetDateTime current) {
        return (
            candidate != null && candidate.isBefore(current) && !candidate.isBefore(current.minus(LIFETIME))
        );
    }

    private synchronized Topic cached(ObjectId conversationId) {
        return topics.get(conversationId);
    }

    private synchronized void remember(ObjectId conversationId, OffsetDateTime at, String text) {
        Topic previous = topics.get(conversationId);
        if (previous != null && !at.isAfter(previous.at())) {
            return;
        }
        topics.put(conversationId, new Topic(at, limited(text)));
        if (topics.size() > MAX_CONVERSATIONS) {
            topics.pollFirstEntry();
        }
    }

    private static String limited(String text) {
        String stripped = text.strip();
        return stripped.substring(0, Math.min(MAX_TOPIC_LENGTH, stripped.length()));
    }

    private record Topic(OffsetDateTime at, String text) {}
}
