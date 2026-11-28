package com.assistantbot;

import com.assistantbot.bot.AssistantBot;
import com.assistantbot.bot.BotPlayer;
import com.assistantbot.command.AssistantCommand;
import com.assistantbot.gui.BotMenu;
import com.assistantbot.gui.BotRemoteItem;
import com.assistantbot.task.ThinkTask;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AssistantMod implements ModInitializer {
    public static final String MOD_ID = "assistant-bot";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        LOGGER.info("Assistant Bot initializing...");

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            AssistantCommand.register(dispatcher);
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            AssistantManager.getInstance().tick(server);
        });

        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> {
            var bot = AssistantManager.getInstance().getBot(sender.getUUID());
            if (bot != null && bot.getCurrentTask() instanceof ThinkTask think) {
                think.hearOwner(message.signedContent());
            }
        });

        // Safety net: if a BotPlayer is disconnected directly (e.g. by another mod),
        // ensure AssistantManager stops its tasks and removes it cleanly.
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            if (handler.player instanceof BotPlayer) {
                AssistantBot bot = AssistantManager.getInstance()
                        .findBot(handler.player.getUUID().toString());
                if (bot != null) {
                    AssistantManager.getInstance().dismiss(bot.getOwnerUuid());
                }
            }
        });

        // Right-clicking the Bot Remote opens the menu (server-side only).
        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (!world.isClientSide()
                    && player instanceof ServerPlayer serverPlayer
                    && BotRemoteItem.isRemote(player.getItemInHand(hand))) {
                BotMenu.open(serverPlayer);
                // Server-authoritative: opening the screen happens only on the
                // logical server. Returning plain SUCCESS would make the client
                // also predict the use, desyncing the player (drift / "underwater"
                // movement). SUCCESS_SERVER keeps the action server-side only.
                return InteractionResult.SUCCESS_SERVER;
            }
            return InteractionResult.PASS;
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            AssistantManager.getInstance().removeAll();
        });

        LOGGER.info("Assistant Bot initialized!");
    }
}
