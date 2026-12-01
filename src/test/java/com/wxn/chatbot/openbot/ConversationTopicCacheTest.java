package com.wxn.chatbot.openbot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.wxn.chatbot.message.document.Message;
import com.wxn.chatbot.message.repository.MessageRepository;
import java.time.OffsetDateTime;
import java.util.List;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

class ConversationTopicCacheTest {

    private static final OffsetDateTime START = OffsetDateTime.parse("2026-11-27T12:00:00Z");

    @Test
    void reusesTopicForFollowUpsUntilItChangesWithinTheSameConversation() {
        var cache = new ConversationTopicCache();
        var repository = mock(MessageRepository.class);
        var id = new ObjectId();
        cache.topicBefore(turn(id, 0, "INBOUND", ""), "Integração com ERP", repository);
        cache.topicBefore(turn(id, 1, "INBOUND", ""), "Obrigado", repository);
        assertThat(cache.topicBefore(turn(id, 2, "INBOUND", ""), "E como funciona?", repository)).isEqualTo(
            "Integração com ERP"
        );
        cache.topicBefore(turn(id, 3, "INBOUND", ""), "Como funciona o Protheus?", repository);
        assertThat(cache.topicBefore(turn(id, 4, "INBOUND", ""), "E quanto custa?", repository)).isEqualTo(
            "Como funciona o Protheus?"
        );
        verifyNoInteractions(repository);
    }

    @Test
    void recoversOnlyEligiblePreviousCustomerMessagesAndExpiresTheTopic() {
        var cache = new ConversationTopicCache();
        var repository = mock(MessageRepository.class);
        var id = new ObjectId();
        var page = PageRequest.of(0, 12);
        when(repository.findByConversationIdOrderByCreatedAtDesc(id, page)).thenReturn(
            List.of(
                turn(id, 7, "INBOUND", "Assunto futuro"),
                turn(id, 5, "OUTBOUND", "Resposta do atendente"),
                turn(id, 3, "INBOUND", "E como funciona?"),
                turn(id, 2, "INBOUND", "Migração de plataforma")
            )
        );
        assertThat(cache.topicBefore(turn(id, 6, "INBOUND", ""), "E quanto custa?", repository)).isEqualTo(
            "Migração de plataforma"
        );
        assertThat(
            cache.topicBefore(turn(new ObjectId(), 6, "INBOUND", ""), "E quanto custa?", repository)
        ).isEmpty();
        assertThat(cache.topicBefore(turn(id, 1900, "INBOUND", ""), "E quanto custa?", repository)).isEmpty();
    }

    private static Message turn(ObjectId id, long seconds, String direction, String text) {
        var message = new Message();
        message.setConversationId(id);
        message.setCreatedAt(START.plusSeconds(seconds));
        message.setDirection(direction);
        message.setContent(new Document("text", text));
        return message;
    }
}
