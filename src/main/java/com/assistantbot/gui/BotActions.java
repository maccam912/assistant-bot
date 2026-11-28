package com.assistantbot.gui;

import com.assistantbot.AssistantManager;
import com.assistantbot.bot.AssistantBot;
import com.assistantbot.bot.BotPlayer;
import com.assistantbot.bot.BotSpawnException;
import com.assistantbot.task.FollowTask;
import com.assistantbot.task.IdleTask;
import com.assistantbot.task.PlanTask;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * Shared bot action logic so the GUI menu and the {@code /assistant} commands
 * have a single source of truth. Each method sends the same chat feedback the
 * commands do, addressed to the acting player.
 */
public final class BotActions {
    private BotActions() {}

    /** Outcome of {@link #summon(ServerPlayer)}. */
    public enum SummonResult {
        /** A new bot was spawned for the player. */
        SUMMONED,
        /** The bot is waiting for another mod (e.g. LuckPerms) to load its data, then joins. */
        SUMMONING,
        /** The player already has a bot (or one on its way); nothing was spawned. */
        ALREADY_HAS_BOT,
        /** The target is itself an assistant bot; bots can't own bots. */
        TARGET_IS_BOT,
        /** The server refused to let the bot join; the player has been told why. */
        FAILED
    }

    public static SummonResult summon(ServerPlayer player) {
        return summon(player, reason -> { });
    }

    /**
     * Summons the player's bot. Each player may only have one: if theirs already
     * exists, no new bot is spawned, but they still get a Bot Remote if they no
     * longer have one in their inventory.
     *
     * @param onFailure also told why, if the bot couldn't join (possibly later, for
     *                  {@link SummonResult#SUMMONING})
     */
    public static SummonResult summon(ServerPlayer player, Consumer<Component> onFailure) {
        if (player instanceof BotPlayer) {
            return SummonResult.TARGET_IS_BOT;
        }

        AssistantManager manager = AssistantManager.getInstance();
        UUID ownerUuid = player.getUUID();
        AssistantBot existing = manager.getBot(ownerUuid);
        if (existing != null || manager.isSummoning(ownerUuid)) {
            boolean gaveRemote = BotRemoteItem.giveTo(player);
            String status = existing != null
                    ? "You already have a bot (" + existing.getBotName() + "). "
                    : "Your bot is already on its way. ";
            player.sendSystemMessage(Component.literal("§e[Assistant] " + status
                    + (gaveRemote ? "Added a Bot Remote to your inventory. " : "")
                    + (existing != null ? "Dismiss it first if you want a new one." : "")), false);
            return SummonResult.ALREADY_HAS_BOT;
        }

        CompletableFuture<AssistantBot> summoning = manager.summon(player);
        if (summoning == null) {
            // Defensive: the manager enforces the same one-bot rule.
            return SummonResult.ALREADY_HAS_BOT;
        }
        MinecraftServer server = player.level().getServer();
        summoning.whenComplete((bot, error) -> {
            // Completed on the server thread. The owner may have relogged meanwhile.
            ServerPlayer owner = server.getPlayerList().getPlayer(ownerUuid);
            if (error != null) {
                if (error instanceof CompletionException wrapped && wrapped.getCause() != null) {
                    error = wrapped.getCause();
                }
                Component reason = error instanceof BotSpawnException spawnError
                        ? spawnError.getReason()
                        : Component.literal(String.valueOf(error.getMessage()));
                if (owner != null) {
                    owner.sendSystemMessage(Component.literal(
                            "§c[Assistant] Your bot couldn't join the server: " + reason.getString()), false);
                }
                onFailure.accept(reason);
                return;
            }
            if (owner != null) {
                BotRemoteItem.giveTo(owner);
                owner.sendSystemMessage(Component.literal("§a[Assistant] Bot summoned!"), false);
            }
        });
        if (!summoning.isDone()) {
            return SummonResult.SUMMONING;
        }
        return summoning.isCompletedExceptionally() ? SummonResult.FAILED : SummonResult.SUMMONED;
    }

    public static void dismiss(ServerPlayer player) {
        if (!AssistantManager.getInstance().hasBot(player.getUUID())) {
            player.sendSystemMessage(Component.literal("§c[Assistant] No bot to dismiss."), false);
            return;
        }
        AssistantManager.getInstance().remove(player.getUUID());
        player.sendSystemMessage(Component.literal("§a[Assistant] Bot dismissed."), false);
    }

    public static void follow(ServerPlayer player) {
        AssistantBot bot = requireBot(player);
        if (bot == null) return;
        bot.setTask(new FollowTask());
        player.sendSystemMessage(Component.literal("§a[Assistant] Following you!"), false);
    }

    public static void stop(ServerPlayer player) {
        AssistantBot bot = requireBot(player);
        if (bot == null) return;
        bot.setTask(new IdleTask());
        player.sendSystemMessage(Component.literal("§a[Assistant] Stopping."), false);
    }

    public static void undo(ServerPlayer player) {
        AssistantBot bot = requireBot(player);
        if (bot == null) return;
        int changedPositions = bot.undoLatestBuild();
        if (changedPositions < 0) {
            player.sendSystemMessage(Component.literal(
                    "§e[Assistant] There is no recent build to undo."), false);
            return;
        }
        player.sendSystemMessage(Component.literal(
                "§a[Assistant] Undoing the latest build (" + changedPositions + " changed blocks)..."), false);
    }

    /** Plan + auto-execute a build, mirroring {@code /assistant build}. */
    public static void build(ServerPlayer player, String description) {
        AssistantBot bot = requireBot(player);
        if (bot == null) return;
        PlanTask planTask = new PlanTask(description, player);
        planTask.setAutoExecute(true);
        bot.setTask(planTask);
        player.sendSystemMessage(
                Component.literal("§a[Assistant] Planning and building: " + description + " (asking LLM...)"),
                false);
    }

    public static void status(ServerPlayer player) {
        AssistantBot bot = requireBot(player);
        if (bot == null) return;
        String status = bot.getStatusString();
        BlockPos pos = bot.getBlockPos();
        player.sendSystemMessage(
                Component.literal("§b[Assistant] Status: " + status + " | Pos: " + pos.toShortString()),
                false);
    }

    /**
     * Returns the player's bot, or null after sending the standard
     * "no bot summoned" message.
     */
    public static AssistantBot requireBot(ServerPlayer player) {
        AssistantBot bot = AssistantManager.getInstance().getBot(player.getUUID());
        if (bot == null) {
            player.sendSystemMessage(
                    Component.literal("§c[Assistant] No bot summoned. Use /assistant summon first."),
                    false);
        }
        return bot;
    }
}
