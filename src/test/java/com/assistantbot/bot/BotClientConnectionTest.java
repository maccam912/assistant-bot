package com.assistantbot.bot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.brigadier.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import org.junit.jupiter.api.Test;

class BotClientConnectionTest {
    @Test
    void hasChannelSoModsTreatBotAsLoggedIn() {
        BotClientConnection connection = new BotClientConnection();
        // Open Parties and Claims skips player-data setup (and later crashes the
        // server tick) for any player whose connection is still "connecting",
        // i.e. has a null channel.
        assertFalse(connection.isConnecting());
        assertTrue(connection.isConnected());
    }

    @Test
    void disconnectPacketAndHandleDisconnectionInvokesKickCallbackOnce() {
        List<Component> reasons = new ArrayList<>();
        BotClientConnection connection = new BotClientConnection(reasons::add);

        Component reason = Component.literal("Kicked by an operator");
        connection.send(new ClientboundDisconnectPacket(reason), null, true);
        connection.setReadOnly();
        connection.handleDisconnection();
        // Calling handleDisconnection again must be a no-op.
        connection.handleDisconnection();

        assertEquals(1, reasons.size());
        assertEquals("Kicked by an operator", reasons.getFirst().getString());
        assertFalse(connection.isConnected());
    }

    @Test
    void directDisconnectAndHandleDisconnectionInvokesCallback() {
        List<Component> reasons = new ArrayList<>();
        BotClientConnection connection = new BotClientConnection(reasons::add);

        connection.disconnect(new DisconnectionDetails(Component.literal("Server shutting down")));
        connection.handleDisconnection();

        assertEquals(1, reasons.size());
        assertEquals("Server shutting down", reasons.getFirst().getString());
        assertFalse(connection.isConnected());
    }

    @Test
    void closeSilentlyPreventsKickCallbackOnNormalDespawn() {
        List<Component> reasons = new ArrayList<>();
        BotClientConnection connection = new BotClientConnection(reasons::add);

        connection.closeSilently();
        connection.send(new ClientboundDisconnectPacket(Component.literal("late")), null, true);
        connection.handleDisconnection();

        assertTrue(reasons.isEmpty());
        assertFalse(connection.isConnected());
    }

    @Test
    void formatBotNameProducesVanillaKickParseableNames() throws Exception {
        assertEquals("Bot_Alice", AssistantBot.formatBotName("Alice"));
        assertEquals("Bot_maccam912", AssistantBot.formatBotName("maccam912"));
        assertEquals("Bot_VeryLongPlay", AssistantBot.formatBotName("VeryLongPlayerName"));
        assertEquals("Bot_Bedrock1", AssistantBot.formatBotName(".Bedrock[1]"));
        assertEquals("Bot_VeryLongPl_2",
                AssistantBot.formatBotName("VeryLongPlayer02", Set.of("bot_verylongplay")));

        for (String name : List.of(
                AssistantBot.formatBotName("Alice"),
                AssistantBot.formatBotName("VeryLongPlayerName"),
                AssistantBot.formatBotName(".Bedrock[1]"),
                AssistantBot.formatBotName("VeryLongPlayer02", Set.of("bot_verylongplay")))) {
            assertTrue(name.length() <= 16, "Name exceeds 16 chars: " + name);
            StringReader reader = new StringReader(name);
            EntityArgument.players().parse(reader);
            assertFalse(reader.canRead(), "Vanilla /kick player parser did not consume entire name: " + name);
        }
    }
}
