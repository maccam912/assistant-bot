package com.assistantbot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AssistantManagerLookupTest {
    private record StubBot(UUID ownerUuid, UUID botUuid, String ownerName, String botName) {}

    private final UUID aliceOwnerUuid = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private final UUID aliceBotUuid = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private final UUID bobOwnerUuid = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private final UUID bobBotUuid = UUID.fromString("44444444-4444-4444-4444-444444444444");

    private final StubBot alice = new StubBot(aliceOwnerUuid, aliceBotUuid, "Alice", "Bot_Alice");
    private final StubBot bob = new StubBot(bobOwnerUuid, bobBotUuid, "Bob", "Bot_Bob");
    private final List<StubBot> bots = List.of(alice, bob);

    private StubBot find(String query) {
        return AssistantManager.findByQuery(
                bots,
                query,
                StubBot::ownerUuid,
                StubBot::botUuid,
                StubBot::ownerName,
                StubBot::botName);
    }

    @Test
    void matchesOfflineOwnerByExactOrCaseInsensitiveName() {
        assertEquals(alice, find("Alice"));
        assertEquals(alice, find("alice"));
        assertEquals(bob, find("  BOB  "));
    }

    @Test
    void matchesByBotDisplayName() {
        assertEquals(alice, find("Bot_Alice"));
        assertEquals(bob, find("bot_bob"));
    }

    @Test
    void matchesByOwnerOrBotUuid() {
        assertEquals(alice, find(aliceOwnerUuid.toString()));
        assertEquals(alice, find(aliceBotUuid.toString()));
        assertEquals(bob, find(bobOwnerUuid.toString()));
        assertEquals(bob, find(bobBotUuid.toString()));
    }

    @Test
    void returnsNullForBlankOrUnknownTargets() {
        assertNull(find(null));
        assertNull(find(""));
        assertNull(find("   "));
        assertNull(find("Charlie"));
        assertNull(find(UUID.randomUUID().toString()));
    }
}
