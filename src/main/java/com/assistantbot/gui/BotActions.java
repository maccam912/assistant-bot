package com.assistantbot.gui;

import com.assistantbot.AssistantManager;
import com.assistantbot.bot.AssistantBot;
import com.assistantbot.bot.BotPlayer;
import com.assistantbot.task.FollowTask;
import com.assistantbot.task.IdleTask;
import com.assistantbot.task.PlanTask;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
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
        /** The player already has a bot; nothing was spawned. */
        ALREADY_HAS_BOT,
        /** The target is itself an assistant bot; bots can't own bots. */
        TARGET_IS_BOT
    }

    /**
     * Summons the player's bot. Each player may only have one: if theirs already
     * exists, no new bot is spawned, but they still get a Bot Remote if they no
     * longer have one in their inventory.
     */
    public static SummonResult summon(ServerPlayer player) {
        if (player instanceof BotPlayer) {
            return SummonResult.TARGET_IS_BOT;
        }

        AssistantManager manager = AssistantManager.getInstance();
        AssistantBot existing = manager.getBot(player.getUUID());
        if (existing != null) {
            boolean gaveRemote = BotRemoteItem.giveTo(player);
            player.sendSystemMessage(Component.literal(
                    "§e[Assistant] You already have a bot (" + existing.getBotName() + "). "
                    + (gaveRemote ? "Added a Bot Remote to your inventory. " : "")
                    + "Dismiss it first if you want a new one."), false);
            return SummonResult.ALREADY_HAS_BOT;
        }

        if (manager.summon(player) == null) {
            // Defensive: the manager enforces the same one-bot rule.
            return SummonResult.ALREADY_HAS_BOT;
        }
        BotRemoteItem.giveTo(player);
        player.sendSystemMessage(Component.literal("§a[Assistant] Bot summoned!"), false);
        return SummonResult.SUMMONED;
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
