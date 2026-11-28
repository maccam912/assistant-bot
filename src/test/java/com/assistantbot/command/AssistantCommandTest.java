package com.assistantbot.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class AssistantCommandTest {
    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static CommandDispatcher<CommandSourceStack> dispatcher() {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        AssistantCommand.register(dispatcher);
        return dispatcher;
    }

    private static CommandSourceStack opSource() {
        return Commands.createCompilationContext(permission -> true);
    }

    private static CommandSourceStack playerSource() {
        return Commands.createCompilationContext(permission -> false);
    }

    @Test
    void parsesOfflineOwnerPrefixCommandsAndExtractsRawName() {
        var dispatcher = dispatcher();
        CommandSourceStack rcon = opSource();

        for (String subcommand : new String[] {"dismiss", "stop", "status", "undo"}) {
            ParseResults<CommandSourceStack> parsed = dispatcher.parse("assistant Alice " + subcommand, rcon);
            assertTrue(parsed.getExceptions().isEmpty(), "Failed to parse: assistant Alice " + subcommand);
            CommandContext<CommandSourceStack> ctx = parsed.getContext().build(parsed.getReader().getString());
            assertNotNull(ctx.getCommand(), "Expected executable command for: assistant Alice " + subcommand);
            assertEquals("Alice", AssistantCommand.extractRawArgument(ctx, "player"));
        }
    }

    @Test
    void parsesDismissTargetByOwnerBotNameOrUuid() {
        var dispatcher = dispatcher();
        CommandSourceStack rcon = opSource();

        ParseResults<CommandSourceStack> byOwner = dispatcher.parse("assistant dismiss Alice", rcon);
        assertTrue(byOwner.getExceptions().isEmpty());
        CommandContext<CommandSourceStack> ownerCtx = byOwner.getContext().build(byOwner.getReader().getString());
        assertNotNull(ownerCtx.getCommand());
        assertEquals("Alice", StringArgumentType.getString(ownerCtx, "target"));

        ParseResults<CommandSourceStack> byBotName = dispatcher.parse("assistant dismiss Bot_Alice", rcon);
        assertTrue(byBotName.getExceptions().isEmpty());
        CommandContext<CommandSourceStack> botCtx = byBotName.getContext().build(byBotName.getReader().getString());
        assertNotNull(botCtx.getCommand());
        assertEquals("Bot_Alice", StringArgumentType.getString(botCtx, "target"));

        ParseResults<CommandSourceStack> byBotPrefix = dispatcher.parse("assistant Bot_Alice dismiss", rcon);
        assertTrue(byBotPrefix.getExceptions().isEmpty());
        CommandContext<CommandSourceStack> botPrefixCtx =
                byBotPrefix.getContext().build(byBotPrefix.getReader().getString());
        assertNotNull(botPrefixCtx.getCommand());
        assertEquals("Bot_Alice", AssistantCommand.extractRawArgument(botPrefixCtx, "player"));

        String uuid = "550e8400-e29b-41d4-a716-446655440000";
        ParseResults<CommandSourceStack> byUuid = dispatcher.parse("assistant dismiss " + uuid, rcon);
        assertTrue(byUuid.getExceptions().isEmpty());
        CommandContext<CommandSourceStack> uuidCtx = byUuid.getContext().build(byUuid.getReader().getString());
        assertNotNull(uuidCtx.getCommand());
        assertEquals(uuid, StringArgumentType.getString(uuidCtx, "target"));
    }

    @Test
    void dismissAllIsSuggestedOnlyToOperatorsAndRejectedForRegularPlayers() throws Exception {
        var dispatcher = dispatcher();

        ParseResults<CommandSourceStack> opParsed = dispatcher.parse("assistant dismiss all", opSource());
        assertTrue(opParsed.getExceptions().isEmpty());
        CommandContext<CommandSourceStack> opCtx = opParsed.getContext().build(opParsed.getReader().getString());
        assertNotNull(opCtx.getCommand());
        assertEquals("all", StringArgumentType.getString(opCtx, "target"));

        ParseResults<CommandSourceStack> opSuggestParse = dispatcher.parse("assistant dismiss ", opSource());
        var opSuggestions = dispatcher.getCompletionSuggestions(opSuggestParse).join().getList();
        assertTrue(opSuggestions.stream().anyMatch(s -> s.getText().equals("all")));

        ParseResults<CommandSourceStack> nonOpSuggestParse = dispatcher.parse("assistant dismiss ", playerSource());
        var nonOpSuggestions = dispatcher.getCompletionSuggestions(nonOpSuggestParse).join().getList();
        assertTrue(nonOpSuggestions.stream().noneMatch(s -> s.getText().equals("all")));

        assertEquals(0, dispatcher.execute("assistant dismiss all", playerSource()));
    }

    @Test
    void rconCommandsHandleEmptyBotListGracefullyWithoutOnlinePlayers() throws Exception {
        var dispatcher = dispatcher();
        CommandSourceStack rcon = opSource();

        assertEquals(0, dispatcher.execute("assistant list", rcon));
        assertEquals(0, dispatcher.execute("assistant dismiss", rcon));
        assertEquals(0, dispatcher.execute("assistant dismiss all", rcon));
        assertEquals(0, dispatcher.execute("assistant all dismiss", rcon));
        assertEquals(0, dispatcher.execute("assistant dismiss OfflineOwner", rcon));
        assertEquals(0, dispatcher.execute("assistant dismiss Bot_OfflineOwner", rcon));
        assertEquals(0, dispatcher.execute("assistant OfflineOwner dismiss", rcon));
        assertEquals(0, dispatcher.execute("assistant Bot_OfflineOwner dismiss", rcon));
        assertEquals(0, dispatcher.execute("assistant OfflineOwner stop", rcon));
        assertEquals(0, dispatcher.execute("assistant OfflineOwner status", rcon));
    }
}
