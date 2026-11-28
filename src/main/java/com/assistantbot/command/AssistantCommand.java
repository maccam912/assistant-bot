package com.assistantbot.command;

import com.assistantbot.AssistantManager;
import com.assistantbot.AssistantMod;
import com.assistantbot.bot.AssistantBot;
import com.assistantbot.gui.BotActions;
import com.assistantbot.gui.BotMenu;
import com.assistantbot.gui.BotRemoteItem;
import com.assistantbot.llm.BuildPlan;
import com.assistantbot.llm.BuildPlanRegistry;
import com.assistantbot.llm.BuildStructure;
import com.assistantbot.llm.VxbCompiler;
import com.assistantbot.task.*;
import com.assistantbot.think.TypesafeConfig;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

/**
 * Brigadier command tree for /assistant.
 *
 * Every subcommand may be prefixed with an optional player name so the
 * command can be issued on someone else's behalf (e.g. from rcon/console, or to
 * help a player who has trouble typing). When the name is omitted, the command
 * acts as the executing player. Commands that operate on an already-summoned bot
 * (such as {@code dismiss}, {@code stop}, {@code status}, and {@code undo}) also
 * resolve offline owners by name, bot name ({@code Bot_<owner>}), or UUID.
 *
 *   /assistant summon                   — spawn your personal bot (one per player)
 *   /assistant dismiss [target|all]     — remove your bot, a named/offline owner's bot, or all bots
 *   /assistant list                     — list all active bots (online & offline owners)
 *   /assistant <player> summon          — spawn <player>'s bot, for them
 *   /assistant <player> dismiss         — remove <player>'s bot (works even if <player> is offline)
 *   /assistant <player> follow | come   — <player>'s bot follows <player>
 *   /assistant <player> build <desc>    — plan + auto-execute for <player>
 *   ... and so on for every subcommand below.
 *
 * Subcommands:
 *   summon                  — spawn the bot
 *   dismiss [target|all]    — remove the bot (supports offline owners & "all" for ops/console)
 *   list                    — list all active bots
 *   follow | come           — bot follows the target player
 *   stop                    — bot goes idle
 *   undo                    — restore the world from before the latest build
 *   mine <pos>              — mine block at position
 *   place <block> <pos>    — place block
 *   deposit                 — deposit inventory into nearest container
 *   plan <description>      — generate a build plan (LLM), returns plan ID
 *   execute <id>           — execute a stored plan at bot's current position
 *   plans                   — list all available build plans
 *   import <url> <desc>    — import a VXB-2 plan from a URL
 *   build <description>    — plan + auto-execute (convenience)
 *   speed [blocks/sec]     — show or change the active/future build rate
 *   status                  — show current task and position
 */
public class AssistantCommand {

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        // The subcommand tree is attached twice: once directly under /assistant
        // (acts as the executing player, plus root-only list and dismiss <target|all>)
        // and once behind an optional leading player-name argument (acts on that
        // player's behalf, with offline owner fallback for existing-bot commands).
        dispatcher.register(
            subcommands(Commands.literal("assistant"), true)
                .then(subcommands(Commands.argument("player", EntityArgument.player()), false))
        );
    }

    /**
     * Attaches every /assistant subcommand to the given builder and returns it,
     * so the same tree can hang off both the root literal and the optional
     * {@code <player>} argument node.
     */
    private static <T extends ArgumentBuilder<CommandSourceStack, T>> T subcommands(T parent, boolean isRoot) {
        var dismissNode = Commands.literal("dismiss")
                .executes(AssistantCommand::dismiss);
        if (isRoot) {
            dismissNode = dismissNode
                    .then(Commands.argument("target", StringArgumentType.greedyString())
                        .suggests(AssistantCommand::suggestActiveBots)
                        .executes(AssistantCommand::dismissTarget));
            parent = parent.then(Commands.literal("list")
                    .executes(AssistantCommand::listBots));
        }
        return parent
                .then(Commands.literal("summon")
                    .executes(AssistantCommand::summon))
                .then(dismissNode)
                .then(Commands.literal("follow")
                    .executes(AssistantCommand::follow))
                .then(Commands.literal("come")
                    .executes(AssistantCommand::follow))
                .then(Commands.literal("stop")
                    .executes(AssistantCommand::stop))
                .then(Commands.literal("think")
                    .executes(AssistantCommand::think)
                    .then(Commands.literal("interval")
                        .executes(AssistantCommand::showThinkInterval)
                        .then(Commands.argument("seconds", DoubleArgumentType.doubleArg(0.25, 60))
                            .executes(AssistantCommand::setThinkInterval)))
                    .then(Commands.literal("goal")
                        .then(Commands.argument("instruction", StringArgumentType.greedyString())
                            .executes(AssistantCommand::thinkGoal))))
                .then(Commands.literal("undo")
                    .executes(AssistantCommand::undo))
                .then(Commands.literal("mine")
                    .then(Commands.argument("pos", BlockPosArgument.blockPos())
                        .executes(AssistantCommand::mine)))
                .then(Commands.literal("place")
                    .then(Commands.argument("block", StringArgumentType.word())
                        .then(Commands.argument("pos", BlockPosArgument.blockPos())
                            .executes(AssistantCommand::place))))
                .then(Commands.literal("deposit")
                    .executes(AssistantCommand::deposit))
                .then(Commands.literal("build")
                    .then(Commands.argument("description", StringArgumentType.greedyString())
                        .executes(AssistantCommand::build)))
                .then(Commands.literal("plan")
                    .then(Commands.argument("description", StringArgumentType.greedyString())
                        .executes(AssistantCommand::plan)))
                .then(Commands.literal("execute")
                    .then(Commands.argument("id", IntegerArgumentType.integer(1))
                        .executes(AssistantCommand::execute)))
                .then(Commands.literal("speed")
                    .executes(AssistantCommand::showBuildSpeed)
                    .then(Commands.argument("blocksPerSecond", DoubleArgumentType.doubleArg(
                                    BuildRateLimiter.MIN_BLOCKS_PER_SECOND))
                        .executes(AssistantCommand::setBuildSpeed)))
                .then(Commands.literal("plans")
                    .executes(AssistantCommand::listPlans))
                .then(Commands.literal("import")
                    .then(Commands.argument("url", StringArgumentType.string())
                        .then(Commands.argument("description", StringArgumentType.greedyString())
                            .executes(AssistantCommand::importPlan))))
                .then(Commands.literal("status")
                    .executes(AssistantCommand::status))
                .then(Commands.literal("menu")
                    .executes(AssistantCommand::menu))
                .then(Commands.literal("remote")
                    .executes(AssistantCommand::remote));
    }

    /**
     * Resolves an online player that a command should act on. If a {@code <player>}
     * argument was given it must match a single online player; otherwise the command
     * acts as the executing player. Returns {@code null} (after sending an error)
     * when the named player can't be found, or when no name was given and there is
     * no executing player (e.g. run from rcon/console).
     */
    private static ServerPlayer resolveTarget(CommandContext<CommandSourceStack> ctx) {
        try {
            return EntityArgument.getPlayer(ctx, "player");
        } catch (IllegalArgumentException noNameGiven) {
            // No <player> argument on this path — act as the executor.
            ServerPlayer self = ctx.getSource().getPlayer();
            if (self == null) {
                ctx.getSource().sendFailure(Component.literal(
                        "[Assistant] No player context. From console/rcon, name a player: "
                        + "/assistant <player> <command>"));
            }
            return self;
        } catch (CommandSyntaxException notFound) {
            ctx.getSource().sendFailure(Component.literal("[Assistant] " + notFound.getMessage()));
            return null;
        }
    }

    /**
     * Extracts the raw input text for a named Brigadier argument node, allowing
     * commands to fall back to offline owner-name lookup when {@link EntityArgument}
     * cannot find an online player.
     */
    static String extractRawArgument(CommandContext<?> ctx, String argName) {
        String input = ctx.getInput();
        for (ParsedCommandNode<?> node : ctx.getNodes()) {
            if (argName.equals(node.getNode().getName())) {
                String raw = node.getRange().get(input);
                return raw == null ? null : raw.trim();
            }
        }
        return null;
    }

    private static CompletableFuture<Suggestions> suggestActiveBots(
            CommandContext<CommandSourceStack> ctx, SuggestionsBuilder builder) {
        String remaining = builder.getRemaining().toLowerCase(Locale.ROOT);
        if (Commands.hasPermission(Commands.LEVEL_GAMEMASTERS).test(ctx.getSource())
                && "all".startsWith(remaining)) {
            builder.suggest("all");
        }
        for (AssistantBot bot : AssistantManager.getInstance().getAllBots()) {
            if (bot.getOwnerName().toLowerCase(Locale.ROOT).startsWith(remaining)) {
                builder.suggest(bot.getOwnerName());
            }
            if (bot.getBotName().toLowerCase(Locale.ROOT).startsWith(remaining)) {
                builder.suggest(bot.getBotName());
            }
        }
        return builder.buildFuture();
    }

    private static String activeBotsHint() {
        List<AssistantBot> bots = AssistantManager.getInstance().getAllBots();
        if (bots.isEmpty()) return "";
        String names = bots.stream().map(AssistantBot::getOwnerName).collect(Collectors.joining(", "));
        return " Active bots: " + names;
    }

    private static int summon(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = resolveTarget(ctx);
        if (player == null) return 0;

        boolean onBehalf = ctx.getSource().getPlayer() != player;
        String name = player.getName().getString();
        BotActions.SummonResult result = BotActions.summon(player, reason -> {
            if (onBehalf) {
                ctx.getSource().sendFailure(Component.literal(
                        "[Assistant] " + name + "'s bot couldn't join the server: " + reason.getString()));
            }
        });
        switch (result) {
            case TARGET_IS_BOT -> ctx.getSource().sendFailure(Component.literal(
                    "[Assistant] " + name + " is an assistant bot. Bots can't summon bots."));
            case SUMMONED -> {
                if (onBehalf) {
                    ctx.getSource().sendSuccess(
                            () -> Component.literal("§a[Assistant] Summoned bot for " + name + "."), false);
                }
            }
            case SUMMONING -> {
                if (onBehalf) {
                    ctx.getSource().sendSuccess(
                            () -> Component.literal("§a[Assistant] Summoning bot for " + name + "..."), false);
                }
            }
            case ALREADY_HAS_BOT -> {
                if (onBehalf) {
                    AssistantBot existing = AssistantManager.getInstance().getBot(player.getUUID());
                    String botName = existing != null ? existing.getBotName() : "a bot on its way";
                    ctx.getSource().sendFailure(Component.literal(
                            "[Assistant] " + name + " already has " + botName + ". Dismiss it first."));
                }
            }
            case FAILED -> { /* reported through the failure callback above */ }
        }
        return result == BotActions.SummonResult.SUMMONED || result == BotActions.SummonResult.SUMMONING ? 1 : 0;
    }

    private static int dismiss(CommandContext<CommandSourceStack> ctx) {
        String rawPlayer = extractRawArgument(ctx, "player");
        if (rawPlayer != null) {
            AssistantBot bot = findBotForPlayerArgument(ctx, rawPlayer);
            if (bot == null) {
                if (rawPlayer.equalsIgnoreCase("all")
                        && Commands.hasPermission(Commands.LEVEL_GAMEMASTERS).test(ctx.getSource())) {
                    return dismissAll(ctx);
                }
                ctx.getSource().sendFailure(Component.literal(
                        "[Assistant] No active bot found for '" + rawPlayer + "'." + activeBotsHint()));
                return 0;
            }
            dismissBot(ctx, bot);
            return 1;
        }

        ServerPlayer self = ctx.getSource().getPlayer();
        if (self == null) {
            ctx.getSource().sendFailure(Component.literal(
                    "[Assistant] Specify a player/bot name or 'all': /assistant dismiss <player|all> "
                    + "or /assistant <player> dismiss." + activeBotsHint()));
            return 0;
        }

        AssistantBot bot = AssistantManager.getInstance().getBot(self.getUUID());
        if (bot == null) {
            ctx.getSource().sendFailure(Component.literal("[Assistant] No bot to dismiss."));
            return 0;
        }
        dismissBot(ctx, bot);
        return 1;
    }

    private static int dismissTarget(CommandContext<CommandSourceStack> ctx) {
        String target = StringArgumentType.getString(ctx, "target").trim();
        AssistantBot bot = AssistantManager.getInstance().findBot(target);
        if (bot == null) {
            if (target.equalsIgnoreCase("all")) {
                if (Commands.hasPermission(Commands.LEVEL_GAMEMASTERS).test(ctx.getSource())) {
                    return dismissAll(ctx);
                }
                ctx.getSource().sendFailure(Component.literal(
                        "[Assistant] Only operators/console can dismiss all bots."));
                return 0;
            }
            ctx.getSource().sendFailure(Component.literal(
                    "[Assistant] No active bot found for '" + target + "'." + activeBotsHint()));
            return 0;
        }

        dismissBot(ctx, bot);
        return 1;
    }

    private static int dismissAll(CommandContext<CommandSourceStack> ctx) {
        List<AssistantBot> removed = AssistantManager.getInstance().dismissAll();
        var server = ctx.getSource().getServer();
        // Also clear bot players the mod lost track of (e.g. left over from a failed spawn).
        List<String> leftovers = server != null
                ? AssistantManager.getInstance().removeUntrackedBotPlayers(server)
                : List.of();
        if (!leftovers.isEmpty()) {
            int leftoverCount = leftovers.size();
            ctx.getSource().sendSuccess(() -> Component.literal(
                    "§a[Assistant] Removed " + leftoverCount + " untracked bot player"
                    + (leftoverCount == 1 ? "" : "s") + ": " + String.join(", ", leftovers) + "."), false);
        }
        if (removed.isEmpty()) {
            if (leftovers.isEmpty()) {
                ctx.getSource().sendSuccess(
                        () -> Component.literal("§e[Assistant] No active bots to dismiss."), false);
            }
            return leftovers.size();
        }

        ServerPlayer caller = ctx.getSource().getPlayer();
        if (server != null) {
            for (AssistantBot bot : removed) {
                ServerPlayer owner = server.getPlayerList().getPlayer(bot.getOwnerUuid());
                if (owner != null && owner != caller && !owner.hasDisconnected()) {
                    owner.sendSystemMessage(Component.literal("§e[Assistant] Your bot was dismissed."), false);
                }
            }
        }

        String owners = removed.stream()
                .map(AssistantBot::getOwnerName)
                .collect(Collectors.joining(", "));
        int count = removed.size();
        ctx.getSource().sendSuccess(() -> Component.literal(
                "§a[Assistant] Dismissed " + count + " bot" + (count == 1 ? "" : "s") + ": " + owners + "."),
                false);
        return count + leftovers.size();
    }

    private static void dismissBot(CommandContext<CommandSourceStack> ctx, AssistantBot bot) {
        String ownerName = bot.getOwnerName();
        ServerPlayer owner = bot.getOwnerPlayer();
        boolean ownerOnline = owner != null && !owner.hasDisconnected();
        ServerPlayer caller = ctx.getSource().getPlayer();

        AssistantManager.getInstance().dismiss(bot.getOwnerUuid());

        if (caller != null && caller.getUUID().equals(bot.getOwnerUuid())) {
            ctx.getSource().sendSuccess(() -> Component.literal("§a[Assistant] Bot dismissed."), false);
            return;
        }

        String suffix = ownerOnline ? "" : " (owner offline)";
        ctx.getSource().sendSuccess(
                () -> Component.literal("§a[Assistant] Dismissed " + ownerName + "'s bot" + suffix + "."),
                false);
        if (ownerOnline) {
            owner.sendSystemMessage(Component.literal("§e[Assistant] Your bot was dismissed."), false);
        }
    }

    private static int listBots(CommandContext<CommandSourceStack> ctx) {
        List<AssistantBot> bots = AssistantManager.getInstance().getAllBots();
        var server = ctx.getSource().getServer();
        List<String> untracked = server == null ? List.of()
                : AssistantManager.getInstance().findUntrackedBotPlayers(server).stream()
                        .map(p -> p.getName().getString())
                        .toList();
        if (!untracked.isEmpty()) {
            String names = String.join(", ", untracked);
            ctx.getSource().sendSuccess(() -> Component.literal(
                    "§e[Assistant] Untracked bot players (" + untracked.size() + "): " + names
                    + ". Remove them with /assistant dismiss all or /kick."), false);
        }
        if (bots.isEmpty()) {
            ctx.getSource().sendSuccess(
                    () -> Component.literal("§e[Assistant] No active bots."), false);
            return 0;
        }

        StringBuilder sb = new StringBuilder("§b[Assistant] Active bots (").append(bots.size()).append("):");
        for (AssistantBot bot : bots) {
            ServerPlayer owner = bot.getOwnerPlayer();
            boolean online = owner != null && !owner.hasDisconnected();
            BlockPos pos = bot.getBlockPos();
            sb.append("\n  §f").append(bot.getBotName())
              .append(" §7(owner: ").append(bot.getOwnerName())
              .append(online ? ", §aonline§7)" : ", offline)")
              .append(" §f— ").append(bot.getStatusString())
              .append(" | Pos: ").append(pos.toShortString());
        }
        String output = sb.toString();
        ctx.getSource().sendSuccess(() -> Component.literal(output), false);
        return bots.size();
    }

    private static int follow(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = resolveTarget(ctx);
        if (player == null) return 0;

        BotActions.follow(player);
        if (ctx.getSource().getPlayer() != player) {
            ctx.getSource().sendSuccess(
                    () -> Component.literal("§a[Assistant] " + player.getName().getString() + "'s bot is now following them."),
                    false);
        }
        return 1;
    }

    private static int stop(CommandContext<CommandSourceStack> ctx) {
        AssistantBot bot = requireBot(ctx);
        if (bot == null) return 0;

        bot.setTask(new IdleTask());
        ServerPlayer caller = ctx.getSource().getPlayer();
        if (caller != null && caller.getUUID().equals(bot.getOwnerUuid())) {
            ctx.getSource().sendSuccess(() -> Component.literal("§a[Assistant] Stopping."), false);
        } else {
            String ownerName = bot.getOwnerName();
            ctx.getSource().sendSuccess(
                    () -> Component.literal("§a[Assistant] Stopped " + ownerName + "'s bot."), false);
            ServerPlayer owner = bot.getOwnerPlayer();
            if (owner != null && !owner.hasDisconnected()) {
                owner.sendSystemMessage(Component.literal("§a[Assistant] Stopping."), false);
            }
        }
        return 1;
    }

    private static int think(CommandContext<CommandSourceStack> ctx) {
        AssistantBot bot = requireBot(ctx);
        if (bot == null) return 0;
        try {
            var task = new ThinkTask(TypesafeConfig.load());
            bot.setTask(task);
            ctx.getSource().sendSuccess(() -> Component.literal(
                    "§a[Assistant] Thinking with TypeSafe every " + task.intervalSeconds()
                    + "s. Ask 'bot, what can you do?', 'bot, protect me', or describe something to build/dig. "
                    + "Owner chat and nearby world state are sent to TypeSafe while active. /assistant stop exits."), false);
            return 1;
        } catch (IllegalArgumentException e) {
            ctx.getSource().sendFailure(Component.literal("[Assistant] " + e.getMessage()));
            return 0;
        }
    }

    private static ThinkTask requireThinking(CommandContext<CommandSourceStack> ctx) {
        AssistantBot bot = requireBot(ctx);
        if (bot == null) return null;
        if (bot.getCurrentTask() instanceof ThinkTask task) return task;
        ctx.getSource().sendFailure(Component.literal("[Assistant] Start /assistant think first."));
        return null;
    }

    private static int showThinkInterval(CommandContext<CommandSourceStack> ctx) {
        var task = requireThinking(ctx);
        if (task == null) return 0;
        ctx.getSource().sendSuccess(() -> Component.literal("§b[Assistant] Think interval: "
                + task.intervalSeconds() + "s. Change with /assistant think interval <seconds>."), false);
        return 1;
    }

    private static int setThinkInterval(CommandContext<CommandSourceStack> ctx) {
        var task = requireThinking(ctx);
        if (task == null) return 0;
        task.setIntervalSeconds(DoubleArgumentType.getDouble(ctx, "seconds"));
        return showThinkInterval(ctx);
    }

    private static int thinkGoal(CommandContext<CommandSourceStack> ctx) {
        var task = requireThinking(ctx);
        if (task == null) return 0;
        task.hearOwner("Bot, " + StringArgumentType.getString(ctx, "instruction"));
        ctx.getSource().sendSuccess(() -> Component.literal("§a[Assistant] Instruction queued for the next decision."), false);
        return 1;
    }

    private static int undo(CommandContext<CommandSourceStack> ctx) {
        AssistantBot bot = requireBot(ctx);
        if (bot == null) return 0;

        int changedPositions = bot.undoLatestBuild();
        if (changedPositions < 0) {
            ctx.getSource().sendSuccess(
                    () -> Component.literal("§e[Assistant] There is no recent build to undo."), false);
            return 1;
        }
        ctx.getSource().sendSuccess(() -> Component.literal(
                "§a[Assistant] Undoing the latest build (" + changedPositions + " changed blocks)..."), false);
        return 1;
    }

    private static int menu(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = resolveTarget(ctx);
        if (player == null) return 0;

        BotMenu.open(player);
        return 1;
    }

    private static int remote(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = resolveTarget(ctx);
        if (player == null) return 0;

        boolean gaveRemote = BotRemoteItem.giveTo(player);
        ctx.getSource().sendSuccess(() -> Component.literal(gaveRemote
                ? "§a[Assistant] Bot Remote added to your inventory."
                : "§e[Assistant] You already have a Bot Remote in your inventory."), false);
        return 1;
    }

    private static int mine(CommandContext<CommandSourceStack> ctx) {
        AssistantBot bot = requireBot(ctx);
        if (bot == null) return 0;

        BlockPos pos = BlockPosArgument.getBlockPos(ctx, "pos");
        bot.setTask(new MineTask(pos));
        ctx.getSource().sendSuccess(
                () -> Component.literal("§a[Assistant] Mining at " + pos.toShortString()), false);
        return 1;
    }

    private static int place(CommandContext<CommandSourceStack> ctx) {
        AssistantBot bot = requireBot(ctx);
        if (bot == null) return 0;

        String blockId = StringArgumentType.getString(ctx, "block");
        BlockPos pos = BlockPosArgument.getBlockPos(ctx, "pos");

        if (!blockId.contains(":")) {
            blockId = "minecraft:" + blockId;
        }

        String finalBlockId = blockId;
        bot.setTask(new PlaceTask(pos, finalBlockId));
        ctx.getSource().sendSuccess(
                () -> Component.literal("§a[Assistant] Placing " + finalBlockId + " at " + pos.toShortString()),
                false);
        return 1;
    }

    private static int deposit(CommandContext<CommandSourceStack> ctx) {
        AssistantBot bot = requireBot(ctx);
        if (bot == null) return 0;

        bot.setTask(new DepositTask());
        ctx.getSource().sendSuccess(
                () -> Component.literal("§a[Assistant] Depositing items to nearest container..."), false);
        return 1;
    }

    private static int build(CommandContext<CommandSourceStack> ctx) {
        AssistantBot bot = requireBot(ctx);
        if (bot == null) return 0;

        ServerPlayer player = resolveTarget(ctx);
        if (player == null) return 0;

        String description = StringArgumentType.getString(ctx, "description");

        PlanTask planTask = new PlanTask(description, player);
        planTask.setAutoExecute(true);
        bot.setTask(planTask);
        ctx.getSource().sendSuccess(
                () -> Component.literal("§a[Assistant] Planning and building: " + description + " (asking LLM...)"),
                false);
        return 1;
    }

    private static int plan(CommandContext<CommandSourceStack> ctx) {
        AssistantBot bot = requireBot(ctx);
        if (bot == null) return 0;

        ServerPlayer player = resolveTarget(ctx);
        if (player == null) return 0;

        String description = StringArgumentType.getString(ctx, "description");

        bot.setTask(new PlanTask(description, player));
        ctx.getSource().sendSuccess(
                () -> Component.literal("§a[Assistant] Planning: " + description + " (asking LLM...)"),
                false);
        return 1;
    }

    private static int execute(CommandContext<CommandSourceStack> ctx) {
        AssistantBot bot = requireBot(ctx);
        if (bot == null) return 0;

        int planId = IntegerArgumentType.getInteger(ctx, "id");
        BuildPlan plan = BuildPlanRegistry.getInstance().get(planId);

        if (plan == null) {
            ctx.getSource().sendSuccess(
                    () -> Component.literal("§c[Assistant] No plan found with ID: " + planId),
                    false);
            return 0;
        }

        BlockPos origin = bot.getBlockPos();
        bot.setTask(new BuildTask(planId, origin));
        ctx.getSource().sendSuccess(
                () -> Component.literal("§a[Assistant] Executing plan #" + planId + " (" + plan.getDescription()
                        + " — " + plan.getBlockCount() + " blocks"
                        + (plan.getClearCount() == 0 ? "" : ", " + plan.getClearCount() + " carve cells")
                        + ") centered at " + origin.toShortString()),
                false);
        return 1;
    }

    private static int showBuildSpeed(CommandContext<CommandSourceStack> ctx) {
        AssistantBot bot = requireBot(ctx);
        if (bot == null) return 0;

        String speed = BuildRateLimiter.format(bot.getBuildSpeedBlocksPerSecond());
        ctx.getSource().sendSuccess(
                () -> Component.literal("§b[Assistant] Build speed: " + speed
                        + " blocks/second. Set it with /assistant speed <blocks-per-second>."),
                false);
        return 1;
    }

    private static int setBuildSpeed(CommandContext<CommandSourceStack> ctx) {
        AssistantBot bot = requireBot(ctx);
        if (bot == null) return 0;

        double blocksPerSecond = DoubleArgumentType.getDouble(ctx, "blocksPerSecond");
        bot.setBuildSpeedBlocksPerSecond(blocksPerSecond);
        String speed = BuildRateLimiter.format(blocksPerSecond);
        ctx.getSource().sendSuccess(
                () -> Component.literal("§a[Assistant] Build speed set to " + speed
                        + " blocks/second. Active and future builds use the new rate."),
                false);
        return 1;
    }

    private static int listPlans(CommandContext<CommandSourceStack> ctx) {
        var plans = BuildPlanRegistry.getInstance().getAll();

        if (plans.isEmpty()) {
            ctx.getSource().sendSuccess(
                    () -> Component.literal("§e[Assistant] No plans available. Use /assistant plan <description> to create one."),
                    false);
            return 1;
        }

        StringBuilder sb = new StringBuilder("§b[Assistant] Available plans:");
        for (BuildPlan plan : plans) {
            sb.append("\n  §f#").append(plan.getId())
              .append(": \"").append(plan.getDescription())
              .append("\" — ").append(plan.getBlockCount())
              .append(" blocks")
              .append(plan.getClearCount() == 0 ? "" : ", " + plan.getClearCount() + " carve cells")
              .append(" (by ").append(plan.getCreatorName()).append(")");
        }

        String output = sb.toString();
        ctx.getSource().sendSuccess(() -> Component.literal(output), false);
        return 1;
    }

    private static int importPlan(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = resolveTarget(ctx);
        if (player == null) return 0;

        String url = StringArgumentType.getString(ctx, "url");
        String description = StringArgumentType.getString(ctx, "description");
        String creatorName = player.getName().getString();

        // Validate URL format
        URI uri;
        try {
            uri = URI.create(url);
            if (uri.getScheme() == null || (!uri.getScheme().equals("http") && !uri.getScheme().equals("https"))) {
                ctx.getSource().sendSuccess(
                        () -> Component.literal("§c[Assistant] Invalid URL — must start with http:// or https://"),
                        false);
                return 0;
            }
        } catch (Exception e) {
            ctx.getSource().sendSuccess(
                    () -> Component.literal("§c[Assistant] Invalid URL: " + e.getMessage()),
                    false);
            return 0;
        }

        ctx.getSource().sendSuccess(
                () -> Component.literal("§e[Assistant] Importing plan from URL..."),
                false);

        // Fetch, parse, sort, and store on a background thread
        var server = ctx.getSource().getServer();
        CompletableFuture.supplyAsync(() -> {
            try {
                HttpClient httpClient = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .build();

                HttpRequest request = HttpRequest.newBuilder()
                        .uri(uri)
                        .timeout(Duration.ofSeconds(30))
                        .GET()
                        .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

                if (response.statusCode() != 200) {
                    return "§c[Assistant] Import failed: HTTP " + response.statusCode();
                }

                String content = response.body();
                VxbCompiler.Compilation compilation = VxbCompiler.compile(content);
                var diagResult = compilation.diagnostics();
                BuildStructure structure = compilation.structure();

                StringBuilder resultMsg = new StringBuilder();
                if (diagResult.hasWarnings()) {
                    resultMsg.append("§e[Assistant] Warnings in imported plan:\n");
                    for (var d : diagResult.getWarnings()) {
                        resultMsg.append("§e  - ").append(d.message()).append(d.lineNum() != null ? " (Line " + d.lineNum() + ")" : "").append("\n");
                    }
                }

                if (structure.getBlocks().isEmpty() && structure.getClearCells().isEmpty()) {
                    return "§c[Assistant] Import failed: parsed structure has no blocks or excavation cells";
                }

                var placementGroups = BuildStructure.planPlacementGroups(structure);
                var sortedBlocks = placementGroups.stream().flatMap(group -> group.blocks().stream()).toList();
                int planId = BuildPlanRegistry.getInstance().storeGrouped(
                        description, creatorName, structure, placementGroups);

                AssistantMod.LOGGER.info("Imported plan #{} from URL ({} blocks, description: \"{}\")",
                        planId, sortedBlocks.size(), description);

                resultMsg.append("§a[Assistant] Plan imported! ID: ").append(planId).append(" (").append(description)
                        .append(" — ").append(sortedBlocks.size()).append(" blocks)");
                if (compilation.automaticCorrections() > 0) {
                    resultMsg.append("\n§e[Assistant] Corrected ").append(compilation.automaticCorrections())
                            .append(" invalid block ID(s) by closest Levenshtein match.");
                }
                return resultMsg.toString();

            } catch (IllegalArgumentException parseError) {
                AssistantMod.LOGGER.warn("Import parse failed: {}", parseError.getMessage());
                return "§c[Assistant] Import failed — VXB-2 parse error: " + parseError.getMessage();
            } catch (Exception e) {
                AssistantMod.LOGGER.warn("Import fetch failed: {}", e.getMessage());
                return "§c[Assistant] Import failed: " + e.getMessage();
            }
        }).thenAccept(message -> {
            // Send result back on the server thread
            server.execute(() -> {
                if (!player.hasDisconnected()) {
                    if (message.contains("\n")) {
                        for (String line : message.split("\n")) {
                            player.sendSystemMessage(Component.literal(line));
                        }
                    } else {
                        player.sendSystemMessage(Component.literal(message));
                    }
                }
            });
        });

        return 1;
    }

    private static int status(CommandContext<CommandSourceStack> ctx) {
        AssistantBot bot = requireBot(ctx);
        if (bot == null) return 0;

        String status = bot.getStatusString();
        BlockPos pos = bot.getBlockPos();
        ServerPlayer caller = ctx.getSource().getPlayer();
        String prefix = (caller != null && caller.getUUID().equals(bot.getOwnerUuid()))
                ? "§b[Assistant] Status: "
                : "§b[Assistant] " + bot.getOwnerName() + "'s bot — Status: ";
        ctx.getSource().sendSuccess(
                () -> Component.literal(prefix + status + " | Pos: " + pos.toShortString()), false);
        return 1;
    }

    /**
     * Resolves an active bot for a command that takes an optional leading {@code <player>}
     * argument. Tries the online player first, then falls back to matching active bots by
     * offline owner name, bot name ({@code Bot_<owner>}), or UUID.
     */
    private static AssistantBot findBotForPlayerArgument(
            CommandContext<CommandSourceStack> ctx, String rawPlayer) {
        if (ctx.getSource().getServer() != null) {
            try {
                ServerPlayer online = EntityArgument.getPlayer(ctx, "player");
                AssistantBot bot = AssistantManager.getInstance().getBot(online.getUUID());
                if (bot != null) return bot;
                // In case the selector matched the BotPlayer entity itself.
                return AssistantManager.getInstance().findBot(online.getUUID().toString());
            } catch (CommandSyntaxException | IllegalArgumentException offlineOrUnmatched) {
                // Fall through to offline owner/bot lookup below.
            }
        }
        return AssistantManager.getInstance().findBot(rawPlayer);
    }

    private static AssistantBot requireBot(CommandContext<CommandSourceStack> ctx) {
        String rawPlayer = extractRawArgument(ctx, "player");
        if (rawPlayer != null) {
            AssistantBot bot = findBotForPlayerArgument(ctx, rawPlayer);
            if (bot == null) {
                ctx.getSource().sendFailure(Component.literal(
                        "[Assistant] No active bot found for '" + rawPlayer + "'." + activeBotsHint()));
            }
            return bot;
        }

        ServerPlayer self = ctx.getSource().getPlayer();
        if (self == null) {
            ctx.getSource().sendFailure(Component.literal(
                    "[Assistant] No player context. From console/rcon, name a player: "
                    + "/assistant <player> <command>" + activeBotsHint()));
            return null;
        }

        AssistantBot bot = AssistantManager.getInstance().getBot(self.getUUID());
        if (bot == null) {
            ctx.getSource().sendSuccess(
                    () -> Component.literal("§c[Assistant] No bot summoned. Use /assistant summon first."),
                    false);
            return null;
        }
        return bot;
    }
}
