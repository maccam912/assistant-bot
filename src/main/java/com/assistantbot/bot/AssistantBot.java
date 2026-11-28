package com.assistantbot.bot;

import com.assistantbot.AssistantManager;
import com.assistantbot.AssistantMod;
import com.assistantbot.nav.BotPathfinder;
import com.assistantbot.task.BotTask;
import com.assistantbot.task.BuildRateLimiter;
import com.assistantbot.task.BuildUndoSnapshot;
import com.assistantbot.task.BuildTask;
import com.assistantbot.task.CombatTask;
import com.assistantbot.task.IdleTask;
import com.assistantbot.task.PlanTask;
import com.assistantbot.task.TickResult;
import com.assistantbot.task.ThinkTask;
import com.assistantbot.task.UndoBuildTask;
import com.mojang.authlib.GameProfile;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Core bot class wrapping a BotPlayer. Owns the state machine that drives
 * tick-by-tick behavior. Inspired by third-principles-bot's mode/interrupt
 * architecture: the current task is the source of truth, combat interrupts
 * save/restore the previous task via boxing.
 */
public class AssistantBot {
    public static final String BOT_NAME_PREFIX = "Bot_";
    private static final int MAX_PLAYER_NAME_LENGTH = 16;

    private final UUID ownerUuid;
    private final String ownerName;
    private final UUID botUuid;
    private final String botName;
    private ServerLevel world;
    private BotPlayer botPlayer;

    private BotTask currentTask;
    private BotTask savedTask; // saved during combat interrupt, restored after
    private float lastKnownHealth;
    private float lastKnownOwnerHealth;
    private BotPathfinder pathfinder;
    private double buildSpeedBlocksPerSecond = BuildRateLimiter.DEFAULT_BLOCKS_PER_SECOND;
    private BuildUndoSnapshot latestBuildUndo;

    private static final int DOWNED_DURATION_TICKS = 2400; // 2 minutes at 20 TPS
    private static final double DOWNED_SPEED_MULTIPLIER = 0.25;
    private static final int ARMOR_THRESHOLD = 10; // iron armor equivalent — skip penalty if armor >= this

    private long downedUntilTick = -1; // -1 = not downed; uses -1 sentinel to avoid tick-0 edge case

    public AssistantBot(ServerPlayer owner) {
        this(owner, Set.of());
    }

    public AssistantBot(ServerPlayer owner, Set<String> takenNamesLowercase) {
        this(owner, UUID.randomUUID(), formatBotName(owner.getName().getString(), takenNamesLowercase));
    }

    /**
     * Spawns a bot with a pre-chosen identity next to {@code owner}.
     *
     * @throws BotSpawnException if the server refused to let the bot join; nothing is left behind
     */
    public AssistantBot(ServerPlayer owner, UUID botUuid, String botName) {
        this.ownerUuid = owner.getUUID();
        this.ownerName = owner.getName().getString();
        this.botUuid = botUuid;
        this.botName = botName;
        this.world = (ServerLevel) owner.level();

        GameProfile profile = new GameProfile(botUuid, botName);
        this.botPlayer = new BotPlayer(world.getServer(), world, profile);
        this.botPlayer.setOnDisconnectCallback(this::onKicked);

        Vec3 ownerPos = owner.position();
        this.botPlayer.spawn(
                ownerPos.x + 1, ownerPos.y, ownerPos.z + 1,
                owner.getYRot(), owner.getXRot()
        );

        // Arm the bot with a netherite sword
        this.botPlayer.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.NETHERITE_SWORD));

        this.currentTask = new IdleTask();
        this.lastKnownHealth = botPlayer.getHealth();
        this.lastKnownOwnerHealth = owner.getHealth();
        this.pathfinder = new BotPathfinder(this);
        this.botPlayer.setOnLethalDamageCallback(this::onLethalDamage);

        AssistantMod.LOGGER.info("Assistant bot {} spawned for {} at {}", botName, ownerName, botPlayer.blockPosition());
    }

    /**
     * Formats a valid, vanilla-{@code /kick}-parseable player name for the bot
     * ({@code Bot_<owner>}, sanitized to {@code [A-Za-z0-9_]} and capped at 16 characters).
     */
    public static String formatBotName(String ownerName) {
        return formatBotName(ownerName, Set.of());
    }

    public static String formatBotName(String ownerName, Set<String> takenNamesLowercase) {
        String raw = (ownerName == null ? "" : ownerName).replaceAll("[^A-Za-z0-9_]", "");
        if (raw.isEmpty()) {
            raw = "Player";
        }
        int maxOwnerChars = MAX_PLAYER_NAME_LENGTH - BOT_NAME_PREFIX.length();
        String base = BOT_NAME_PREFIX + (raw.length() > maxOwnerChars ? raw.substring(0, maxOwnerChars) : raw);
        if (takenNamesLowercase == null || !takenNamesLowercase.contains(base.toLowerCase(Locale.ROOT))) {
            return base;
        }
        for (int suffix = 2; suffix < 100; suffix++) {
            String suffixStr = "_" + suffix;
            int prefixLen = Math.min(base.length(), MAX_PLAYER_NAME_LENGTH - suffixStr.length());
            String candidate = base.substring(0, prefixLen) + suffixStr;
            if (!takenNamesLowercase.contains(candidate.toLowerCase(Locale.ROOT))) {
                return candidate;
            }
        }
        return base;
    }

    public void tick() {
        if (botPlayer == null || world == null) return;

        checkCombatInterrupt();

        TickResult result = currentTask.tick(this);

        switch (result) {
            case CONTINUE -> { /* keep ticking */ }
            case COMPLETE -> onTaskComplete();
            case FAILED -> onTaskFailed();
        }

        lastKnownHealth = botPlayer.getHealth();
        ServerPlayer owner = getOwnerPlayer();
        if (owner != null) {
            lastKnownOwnerHealth = owner.getHealth();
        }
    }

    private void checkCombatInterrupt() {
        // ThinkTask owns its combat decisions and must remain responsive to chat while fighting.
        if (currentTask instanceof CombatTask || currentTask instanceof ThinkTask) return;

        // Check 1: bot itself took damage
        float currentHealth = botPlayer.getHealth();
        if (currentHealth < lastKnownHealth) {
            enterCombat(null);
            AssistantMod.LOGGER.info("Bot entering combat — self-damage (health {} -> {})", lastKnownHealth, currentHealth);
            return;
        }

        // Check 2: owner took damage
        ServerPlayer owner = getOwnerPlayer();
        if (owner != null) {
            float ownerHealth = owner.getHealth();
            if (ownerHealth < lastKnownOwnerHealth) {
                Entity attacker = owner.getLastHurtByMob();
                enterCombat(attacker);
                AssistantMod.LOGGER.info("Bot entering combat — owner attacked (owner health {} -> {}, attacker: {})",
                        lastKnownOwnerHealth, ownerHealth,
                        attacker != null ? attacker.getType().getDescription().getString() : "unknown");
            }
        }
    }

    private void enterCombat(Entity initialTarget) {
        savedTask = currentTask;
        currentTask = (initialTarget != null) ? new CombatTask(initialTarget) : new CombatTask();
        currentTask.onStart(this);
    }

    private void onTaskComplete() {
        // Auto-execute chaining: if PlanTask completed with autoExecute, start BuildTask
        if (currentTask instanceof PlanTask planTask && planTask.isAutoExecute()) {
            int planId = planTask.getLastPlanId();
            if (planId > 0) {
                AssistantMod.LOGGER.info("Plan #{} complete, auto-executing build at {}", planId, getBlockPos());
                currentTask = new BuildTask(planId, getBlockPos());
                currentTask.onStart(this);
                return;
            }
        }

        if (currentTask instanceof CombatTask && savedTask != null) {
            AssistantMod.LOGGER.info("Combat complete, resuming previous task");
            currentTask = savedTask;
            savedTask = null;
        } else {
            currentTask = new IdleTask();
        }
    }

    private void onTaskFailed() {
        AssistantMod.LOGGER.warn("Task failed: {}", currentTask.getClass().getSimpleName());
        if (currentTask instanceof CombatTask && savedTask != null) {
            currentTask = savedTask;
            savedTask = null;
        } else {
            currentTask = new IdleTask();
        }
    }

    /**
     * Returns the current speed multiplier. 0.25 when downed, 1.0 normally.
     * Used by NavigationHelper to scale movement speed.
     */
    public double getSpeedMultiplier() {
        if (downedUntilTick >= 0) {
            long currentTick = world.getServer().getTickCount();
            if (currentTick < downedUntilTick) {
                return DOWNED_SPEED_MULTIPLIER;
            } else {
                downedUntilTick = -1; // recovered
                AssistantMod.LOGGER.info("Bot recovered from downed state");
            }
        }
        return 1.0;
    }

    /**
     * Sets the placement/finalization rate used by both active and future
     * builds. BuildTask reads this value every task tick, so changes take
     * effect without restarting the task.
     */
    public void setBuildSpeedBlocksPerSecond(double blocksPerSecond) {
        if (!BuildRateLimiter.isValid(blocksPerSecond)) {
            throw new IllegalArgumentException(
                    "Build speed must be at least "
                            + BuildRateLimiter.format(BuildRateLimiter.MIN_BLOCKS_PER_SECOND)
                            + " blocks per second");
        }
        buildSpeedBlocksPerSecond = blocksPerSecond;
    }

    public double getBuildSpeedBlocksPerSecond() {
        return buildSpeedBlocksPerSecond;
    }

    /** Starts a fresh one-build undo history once a valid build actually starts. */
    public BuildUndoSnapshot beginBuildUndo() {
        latestBuildUndo = new BuildUndoSnapshot(world);
        return latestBuildUndo;
    }

    /**
     * Interrupts any active work and starts restoring the latest build. Returns
     * the number of positions queued, or {@code -1} when there is no build to undo.
     * The history is consumed immediately, making undo intentionally one-shot.
     */
    public int undoLatestBuild() {
        if (latestBuildUndo == null) return -1;

        if (currentTask != null) currentTask.onStop(this);
        if (savedTask != null && savedTask != currentTask) savedTask.onStop(this);
        savedTask = null;

        BuildUndoSnapshot snapshot = latestBuildUndo;
        latestBuildUndo = null;
        currentTask = new UndoBuildTask(snapshot);
        currentTask.onStart(this);
        return snapshot.size();
    }

    private void onLethalDamage() {
        // Already downed — don't spam the log
        if (downedUntilTick >= 0) return;

        int armor = botPlayer.getArmorValue();
        if (armor >= ARMOR_THRESHOLD) {
            AssistantMod.LOGGER.info("Lethal damage absorbed by armor (armor={}), no slowdown", armor);
            return;
        }

        long currentTick = world.getServer().getTickCount();
        downedUntilTick = currentTick + DOWNED_DURATION_TICKS;
        AssistantMod.LOGGER.info("Bot downed! Moving at 25% speed for 2 minutes (armor={})", armor);
    }

    public void setTask(BotTask task) {
        if (currentTask != null) {
            currentTask.onStop(this);
        }
        if (savedTask != null && savedTask != currentTask) savedTask.onStop(this);
        savedTask = null;
        this.currentTask = task;
        task.onStart(this);
    }

    private void onKicked(Component reason) {
        String reasonText = reason != null ? reason.getString() : "Kicked";
        AssistantMod.LOGGER.info("Assistant bot {} kicked ({}), dismissing", botName, reasonText);
        ServerPlayer owner = getOwnerPlayer();
        if (owner != null && !owner.hasDisconnected()) {
            owner.sendSystemMessage(Component.literal(
                    "§e[Assistant] Your bot (" + botName + ") was kicked: " + reasonText), false);
        }
        if (!AssistantManager.getInstance().dismiss(ownerUuid, reason)) {
            destroy(reason);
        }
    }

    public void destroy() {
        destroy(null);
    }

    public void destroy(@Nullable Component disconnectReason) {
        // Each cleanup step is isolated so a failing task cleanup can't skip the despawn:
        // a bot dropped from AssistantManager but left in the world would be an orphan
        // that no longer counts toward its owner's one-bot limit.
        if (currentTask != null) {
            BotTask task = currentTask;
            currentTask = null;
            runCleanup("stop its current task", () -> task.onStop(this));
        }
        if (savedTask != null) {
            BotTask saved = savedTask;
            savedTask = null;
            runCleanup("stop its saved task", () -> saved.onStop(this));
        }
        if (pathfinder != null) {
            BotPathfinder finder = pathfinder;
            runCleanup("clear its path", finder::destroy);
            pathfinder = null;
        }
        if (botPlayer != null) {
            BotPlayer player = botPlayer;
            botPlayer = null;
            player.despawn(disconnectReason);
        }
        world = null;
        AssistantMod.LOGGER.info("Assistant bot {} (for {}) destroyed", botName, ownerName);
    }

    private void runCleanup(String step, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException e) {
            AssistantMod.LOGGER.warn("Assistant bot {} failed to {} while being destroyed", botName, step, e);
        }
    }

    // --- Accessors ---

    public ServerPlayer getFakePlayer() { return botPlayer; }
    public ServerLevel getWorld() { return world; }
    public UUID getOwnerUuid() { return ownerUuid; }
    public String getOwnerName() { return ownerName; }
    public UUID getBotUuid() { return botUuid; }
    public String getBotName() { return botName; }
    public NameAndId getOwnerIdentity() { return new NameAndId(ownerUuid, ownerName); }
    public GameProfile getOwnerFakeProfile() { return new GameProfile(ownerUuid, botName); }
    public BotTask getCurrentTask() { return currentTask; }
    public BotPathfinder getPathfinder() { return pathfinder; }

    public ServerPlayer getOwnerPlayer() {
        return world == null ? null : world.getServer().getPlayerList().getPlayer(ownerUuid);
    }

    public Vec3 getPos() { return botPlayer.position(); }
    public BlockPos getBlockPos() { return botPlayer.blockPosition(); }

    public String getStatusString() {
        String taskStatus = currentTask.getStatusString();
        if (currentTask instanceof BuildTask || currentTask instanceof UndoBuildTask) {
            taskStatus += " @ " + BuildRateLimiter.format(buildSpeedBlocksPerSecond) + " blocks/s";
        }
        if (downedUntilTick >= 0) {
            long currentTick = world.getServer().getTickCount();
            if (currentTick < downedUntilTick) {
                long remainingTicks = downedUntilTick - currentTick;
                long remainingSeconds = remainingTicks / 20;
                return taskStatus + " (downed, " + remainingSeconds + "s remaining)";
            }
        }
        return taskStatus;
    }
}
