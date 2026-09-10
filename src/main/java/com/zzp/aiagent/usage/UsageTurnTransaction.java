package com.zzp.aiagent.usage;

import com.zzp.aiagent.conversation.ConversationStore;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("!test")
@RequiredArgsConstructor
public class UsageTurnTransaction {
    private final ConversationStore conversations;
    private final UsageReservationService reservations;

    public record AcceptedTurn(ConversationStore.Turn turn, UsageReservation reservation) {}

    @Transactional
    public AcceptedTurn begin(String externalConversationId, String requestKey, String requestHash, UsageAction action) {
        ConversationStore.Turn turn = conversations.begin(externalConversationId, requestKey, requestHash);
        if (turn.result() != null) return new AcceptedTurn(turn, null);
        UsageReservation reservation = reservations.reserve(turn.conversationId(), turn.id(), requestKey, action);
        return new AcceptedTurn(turn, reservation);
    }
}
