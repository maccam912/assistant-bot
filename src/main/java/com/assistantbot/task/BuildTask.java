package com.assistantbot.task;

import com.assistantbot.AssistantMod;
import com.assistantbot.bot.AssistantBot;
import com.assistantbot.llm.BlockIdResolver;
import com.assistantbot.llm.BlockStateResolver;
import com.assistantbot.llm.BuildPlan;
import com.assistantbot.llm.BuildPlanRegistry;
import com.assistantbot.llm.BuildStructure.BlockEntry;
import com.assistantbot.llm.BuildStructure.Cell;
import com.assistantbot.llm.BuildStructure.PlacementGroup;
import com.assistantbot.util.ClaimGuard;
import com.assistantbot.util.LookHelper;
import com.assistantbot.util.NavigationHelper;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Execute phase of the build pipeline: looks up a stored plan from
 * BuildPlanRegistry, waits 5 seconds, clears the build area, then
 * places blocks at the bot's configured blocks-per-second rate.
 *
 * Phases: WAITING -> CLEARING -> PLACING -> FINALIZING -> DONE
 *
 * The bot's position at execute time is the horizontal center of the declared
 * plan size, so the same plan can be stamped at different locations.
 */
public class BuildTask implements BotTask {

    private enum BuildPhase { WAITING, CLEARING, PLACING, FINALIZING, DONE }
    private enum PlacementOutcome { PLACED, BLOCKED_BY_CLAIM, FAILED }

    private static final int MAX_RETRIES_PER_BLOCK = 3;
    private static final int WAIT_TICKS = 20; // 20 task-ticks * 5 game ticks = 100 game ticks = 5 seconds
    private static final double VISUAL_REPOSITION_START_DISTANCE = 2.0;
    private static final double VISUAL_REPOSITION_TELEPORT_DISTANCE = 6.0;
    private static final double VISUAL_SNAP_RADIUS = 1.5;
    private static final double BUILD_VISUAL_MOVE_SPEED = 0.26;

    private final int planId;
    private final BlockPos centerPos;
    private BlockPos originPos;

    private BuildPhase phase;
    private BuildPlan plan; // resolved from registry in onStart

    // Wait state
    private int waitTicksRemaining;

    // Placement state
    private List<BlockEntry> sortedBlocks;
    private List<PlacementGroup> placementGroups;
    private int currentOperationIndex;
    private Map<Integer, Integer> retryCount;
    private List<Integer> retryQueue;
    private int totalPlaced;
    private int totalSkipped;
    private final Set<BlockPos> blockedByClaims = new HashSet<>();
    private boolean loggedClaimBlock;
    private int finalizeBlockIndex;
    private final BuildRateLimiter rateLimiter;
    private BuildUndoSnapshot undoSnapshot;

    // Clearing state
    private BlockPos clearMin;
    private BlockPos clearMax;
    private int clearCurrentY;
    private int totalCleared;
    private int clearCellIndex;

    public BuildTask(int planId, BlockPos centerPos) {
        this.planId = planId;
        this.centerPos = centerPos;
        this.phase = BuildPhase.WAITING;
        this.retryCount = new HashMap<>();
        this.retryQueue = new ArrayList<>();
        this.waitTicksRemaining = WAIT_TICKS;
        this.rateLimiter = new BuildRateLimiter();
    }

    @Override
    public void onStart(AssistantBot bot) {
        plan = BuildPlanRegistry.getInstance().get(planId);
        if (plan == null) {
            AssistantMod.LOGGER.error("BuildTask started with invalid plan ID: {}", planId);
            sendMessage(bot, "§c[Assistant] No plan found with ID: " + planId);
            return;
        }

        sortedBlocks = plan.getSortedBlocks();
        placementGroups = plan.getPlacementGroups();
        originPos = centeredOrigin(centerPos, plan);
        undoSnapshot = bot.beginBuildUndo();
        currentOperationIndex = 0;
        totalPlaced = 0;
        totalSkipped = 0;

        AssistantMod.LOGGER.info("BuildTask starting: plan #{} \"{}\" ({} blocks) centered at {} (local origin {})",
                planId, plan.getDescription(), sortedBlocks.size(), centerPos, originPos);
        sendMessage(bot, "§a[Assistant] Building plan #" + planId + " in 5 seconds... ("
                + plan.getDescription() + " — " + sortedBlocks.size() + " blocks at "
                + BuildRateLimiter.format(bot.getBuildSpeedBlocksPerSecond()) + " blocks/s"
                + (plan.getClearCount() == 0 ? "" : ", " + plan.getClearCount() + " carve cells") + ")");
    }

    @Override
    public void onStop(AssistantBot bot) {
        NavigationHelper.stopMoving(bot);
        bot.getPathfinder().clearPath();
    }

    @Override
    public TickResult tick(AssistantBot bot) {
        if (plan == null) {
            return TickResult.FAILED;
        }

        return switch (phase) {
            case WAITING -> tickWaiting(bot);
            case CLEARING -> tickClearing(bot);
            case PLACING -> tickPlacing(bot);
            case FINALIZING -> tickFinalizing(bot);
            case DONE -> TickResult.COMPLETE;
        };
    }

    // --- Phase: WAITING (5-second countdown) ---

    private TickResult tickWaiting(AssistantBot bot) {
        waitTicksRemaining--;
        if (waitTicksRemaining > 0) {
            return TickResult.CONTINUE;
        }

        // Transition to clearing
        computeClearBounds();
        clearCurrentY = clearMax.getY();
        totalCleared = 0;
        clearCellIndex = 0;
        phase = BuildPhase.CLEARING;
        AssistantMod.LOGGER.info("Wait complete. {} terrain for plan #{}",
                plan.shouldPreserveTerrain() ? "Clearing only explicitly carved cells" : "Clearing build bounds", planId);
        return TickResult.CONTINUE;
    }

    // --- Phase: CLEARING ---

    private void computeClearBounds() {
        if (plan.getSizeX() > 0 && plan.getSizeY() > 0 && plan.getSizeZ() > 0) {
            clearMin = originPos;
            clearMax = originPos.offset(plan.getSizeX() - 1, plan.getSizeY() - 1, plan.getSizeZ() - 1);
            return;
        }
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (BlockEntry entry : sortedBlocks) {
            minX = Math.min(minX, entry.x());
            minY = Math.min(minY, entry.y());
            minZ = Math.min(minZ, entry.z());
            maxX = Math.max(maxX, entry.x());
            maxY = Math.max(maxY, entry.y());
            maxZ = Math.max(maxZ, entry.z());
        }
        for (Cell cell : plan.getClearCells()) {
            minX = Math.min(minX, cell.x());
            minY = Math.min(minY, cell.y());
            minZ = Math.min(minZ, cell.z());
            maxX = Math.max(maxX, cell.x());
            maxY = Math.max(maxY, cell.y());
            maxZ = Math.max(maxZ, cell.z());
        }
        clearMin = originPos.offset(new Vec3i(minX, minY, minZ));
        clearMax = originPos.offset(new Vec3i(maxX, maxY, maxZ));
    }

    private TickResult tickClearing(AssistantBot bot) {
        if (plan.shouldPreserveTerrain()) return tickClearingExplicitCells(bot);

        if (clearCurrentY < clearMin.getY()) {
            AssistantMod.LOGGER.info("Clearing complete: {} blocks removed", totalCleared);
            phase = BuildPhase.PLACING;
            return TickResult.CONTINUE;
        }

        ServerLevel world = bot.getWorld();
        BlockState air = Blocks.AIR.defaultBlockState();

        for (int x = clearMin.getX(); x <= clearMax.getX(); x++) {
            for (int z = clearMin.getZ(); z <= clearMax.getZ(); z++) {
                BlockPos pos = new BlockPos(x, clearCurrentY, z);
                if (!world.getBlockState(pos).isAir()) {
                    if (!ClaimGuard.canBreakBlock(bot, pos, true)) {
                        recordClaimBlocked(pos);
                        continue;
                    }
                    undoSnapshot.capture(pos);
                    world.setBlock(pos, air, Block.UPDATE_ALL);
                    totalCleared++;
                }
            }
        }

        Vec3 layerCenter = new Vec3(
                (clearMin.getX() + clearMax.getX()) / 2.0 + 0.5,
                clearCurrentY + 0.5,
                (clearMin.getZ() + clearMax.getZ()) / 2.0 + 0.5
        );
        LookHelper.lookAt(bot.getFakePlayer(), layerCenter);

        clearCurrentY--;
        return TickResult.CONTINUE;
    }

    private TickResult tickClearingExplicitCells(AssistantBot bot) {
        List<Cell> clearCells = plan.getClearCells();
        ServerLevel world = bot.getWorld();
        BlockState air = Blocks.AIR.defaultBlockState();
        int budget = Math.max(1, rateLimiter.takeBlockBudget(bot.getBuildSpeedBlocksPerSecond()));
        for (int i = 0; i < budget && clearCellIndex < clearCells.size(); i++) {
            Cell cell = clearCells.get(clearCellIndex++);
            BlockPos pos = originPos.offset(new Vec3i(cell.x(), cell.y(), cell.z()));
            if (!world.getBlockState(pos).isAir()) {
                if (!ClaimGuard.canBreakBlock(bot, pos, true)) {
                    recordClaimBlocked(pos);
                    continue;
                }
                undoSnapshot.capture(pos);
                world.setBlock(pos, air, Block.UPDATE_ALL);
                totalCleared++;
            }
        }
        if (clearCellIndex >= clearCells.size()) {
            AssistantMod.LOGGER.info("Terrain-preserving clear complete: {} explicit cells removed", totalCleared);
            phase = BuildPhase.PLACING;
        }
        return TickResult.CONTINUE;
    }

    static BlockPos centeredOrigin(BlockPos center, BuildPlan plan) {
        int localCenterX;
        int localCenterZ;
        if (plan.getSizeX() > 0 && plan.getSizeZ() > 0) {
            localCenterX = plan.getSizeX() / 2;
            localCenterZ = plan.getSizeZ() / 2;
        } else {
            int minX = plan.getSortedBlocks().stream().mapToInt(BlockEntry::x).min().orElse(0);
            int maxX = plan.getSortedBlocks().stream().mapToInt(BlockEntry::x).max().orElse(0);
            int minZ = plan.getSortedBlocks().stream().mapToInt(BlockEntry::z).min().orElse(0);
            int maxZ = plan.getSortedBlocks().stream().mapToInt(BlockEntry::z).max().orElse(0);
            localCenterX = Math.floorDiv(minX + maxX, 2);
            localCenterZ = Math.floorDiv(minZ + maxZ, 2);
        }
        return center.offset(-localCenterX, 0, -localCenterZ);
    }

    // --- Phase: PLACING ---

    private TickResult tickPlacing(AssistantBot bot) {
        if (currentOperationIndex >= placementGroups.size() && retryQueue.isEmpty()) {
            beginFinalizing(bot);
            return TickResult.CONTINUE;
        }

        int blockBudget = rateLimiter.takeBlockBudget(bot.getBuildSpeedBlocksPerSecond());
        for (int i = 0; i < blockBudget; i++) {
            if (currentOperationIndex < placementGroups.size()) {
                attemptNextOperation(bot);
            } else if (!retryQueue.isEmpty()) {
                attemptNextRetry(bot);
            } else {
                beginFinalizing(bot);
                return TickResult.CONTINUE;
            }
        }
        return TickResult.CONTINUE;
    }

    private void attemptNextOperation(AssistantBot bot) {
        PlacementGroup group = placementGroups.get(currentOperationIndex);
        BlockEntry first = group.blocks().getFirst();
        BlockPos worldPos = originPos.offset(new Vec3i(first.x(), first.y(), first.z()));
        PlacementOutcome outcome = attemptPlacementGroupThisTick(bot, group);

        switch (outcome) {
            case PLACED -> totalPlaced += group.blocks().size();
            case BLOCKED_BY_CLAIM -> { /* recorded in blockedByClaims; do not retry */ }
            case FAILED -> {
                int retries = retryCount.getOrDefault(currentOperationIndex, 0);
                if (retries < MAX_RETRIES_PER_BLOCK) {
                    retryCount.put(currentOperationIndex, retries + 1);
                    retryQueue.add(currentOperationIndex);
                } else {
                    totalSkipped += group.blocks().size();
                    AssistantMod.LOGGER.warn("Skipping placement group {} at {} after {} retries",
                            group.id(), worldPos, MAX_RETRIES_PER_BLOCK);
                }
            }
        }

        currentOperationIndex++;
    }

    private void attemptNextRetry(AssistantBot bot) {
        int blockIdx = retryQueue.remove(0);
        PlacementGroup group = placementGroups.get(blockIdx);
        BlockEntry first = group.blocks().getFirst();
        BlockPos worldPos = originPos.offset(new Vec3i(first.x(), first.y(), first.z()));
        PlacementOutcome outcome = attemptPlacementGroupThisTick(bot, group);

        switch (outcome) {
            case PLACED -> totalPlaced += group.blocks().size();
            case BLOCKED_BY_CLAIM -> { /* recorded in blockedByClaims; do not retry */ }
            case FAILED -> {
                int retries = retryCount.getOrDefault(blockIdx, 0);
                if (retries < MAX_RETRIES_PER_BLOCK) {
                    retryCount.put(blockIdx, retries + 1);
                    retryQueue.add(blockIdx);
                } else {
                    totalSkipped += group.blocks().size();
                    AssistantMod.LOGGER.warn("Permanently skipping placement group {} at {}", group.id(), worldPos);
                }
            }
        }
    }

    private void beginFinalizing(AssistantBot bot) {
        NavigationHelper.stopMoving(bot);
        bot.getPathfinder().clearPath();
        finalizeBlockIndex = 0;
        phase = BuildPhase.FINALIZING;
    }

    /**
     * Reconcile neighbor-derived states against the completed build. Direct
     * server placement starts panes/fences/walls from their default state;
     * this pass gives every block a completed set of neighbors from which to
     * derive connections, stair corners, and other contextual shapes.
     */
    private TickResult tickFinalizing(AssistantBot bot) {
        ServerLevel world = bot.getWorld();
        int blockBudget = rateLimiter.takeBlockBudget(bot.getBuildSpeedBlocksPerSecond());
        for (int i = 0; i < blockBudget; i++) {
            if (finalizeBlockIndex >= sortedBlocks.size()) {
                phase = BuildPhase.DONE;
                int blockedCount = blockedByClaims.size();
                AssistantMod.LOGGER.info("Build complete: {} placed, {} skipped, {} blocked by claims (plan #{})",
                        totalPlaced, totalSkipped, blockedCount, planId);
                sendMessage(bot, "§a[Assistant] Build complete! " + totalPlaced + " blocks placed"
                        + (totalCleared > 0 ? ", " + totalCleared + " terrain blocks cleared" : "")
                        + (blockedCount > 0 ? ", §e" + blockedCount + " blocked by claims§a" : "")
                        + (totalSkipped > 0 ? " (" + totalSkipped + " skipped)" : "")
                        + " — plan #" + planId);
                return TickResult.COMPLETE;
            }

            BlockEntry entry = sortedBlocks.get(finalizeBlockIndex++);
            BlockPos worldPos = originPos.offset(new Vec3i(entry.x(), entry.y(), entry.z()));
            if (blockedByClaims.contains(worldPos)) {
                continue;
            }
            BlockState current = world.getBlockState(worldPos);
            if (current.isAir()) {
                continue;
            }
            if (!ClaimGuard.canPlaceBlock(bot, worldPos, null, false)) {
                recordClaimBlocked(worldPos);
                continue;
            }

            BlockState reconciled = Block.updateFromNeighbourShapes(current, world, worldPos);
            if (!reconciled.equals(current)) {
                world.setBlock(worldPos, reconciled, Block.UPDATE_ALL);
            }
        }
        return TickResult.CONTINUE;
    }

    private PlacementOutcome attemptPlacementGroupThisTick(AssistantBot bot, PlacementGroup group) {
        for (BlockEntry member : group.blocks()) {
            BlockPos memberPos = originPos.offset(new Vec3i(member.x(), member.y(), member.z()));
            if (!ClaimGuard.canPlaceOrReplaceBlock(bot, memberPos, true)) {
                for (BlockEntry skipped : group.blocks()) {
                    recordClaimBlocked(originPos.offset(new Vec3i(skipped.x(), skipped.y(), skipped.z())));
                }
                return PlacementOutcome.BLOCKED_BY_CLAIM;
            }
        }

        BlockEntry entry = group.blocks().getFirst();
        BlockPos worldPos = originPos.offset(new Vec3i(entry.x(), entry.y(), entry.z()));
        Vec3 targetCenter = Vec3.atCenterOf(worldPos);
        double distance = bot.getPos().distanceTo(targetCenter);

        if (distance > VISUAL_REPOSITION_TELEPORT_DISTANCE) {
            NavigationHelper.teleportNear(bot, targetCenter);
            snapCloseToTarget(bot, targetCenter);
            NavigationHelper.moveToward(bot, targetCenter, BUILD_VISUAL_MOVE_SPEED);
        } else if (distance > VISUAL_REPOSITION_START_DISTANCE) {
            NavigationHelper.navigateTo(bot, worldPos, BUILD_VISUAL_MOVE_SPEED);
            snapCloseToTarget(bot, targetCenter);
        } else {
            NavigationHelper.moveToward(bot, targetCenter, BUILD_VISUAL_MOVE_SPEED);
        }

        LookHelper.lookAt(bot.getFakePlayer(), targetCenter);
        boolean ok = !group.atomic()
                ? placeBlockServerEnforced(bot.getWorld(), worldPos, entry.blockId())
                : placeAtomicGroup(bot.getWorld(), group);
        return ok ? PlacementOutcome.PLACED : PlacementOutcome.FAILED;
    }

    /** Install every member before neighbor updates, so doors and beds cannot destroy half of themselves. */
    private boolean placeAtomicGroup(ServerLevel world, PlacementGroup group) {
        List<BlockState> states = new ArrayList<>();
        List<BlockPos> positions = new ArrayList<>();
        for (BlockEntry entry : group.blocks()) {
            Identifier id = Identifier.tryParse(BlockIdResolver.normalizeBaseId(entry.blockId()));
            if (id == null || !BuiltInRegistries.BLOCK.containsKey(id)) return false;
            Block block = BuiltInRegistries.BLOCK.getValue(id);
            try {
                states.add(BlockStateResolver.resolve(block, entry.blockId()));
            } catch (IllegalArgumentException e) {
                AssistantMod.LOGGER.warn("Invalid atomic block state '{}': {}", entry.blockId(), e.getMessage());
                return false;
            }
            positions.add(originPos.offset(new Vec3i(entry.x(), entry.y(), entry.z())));
        }

        for (int i = 0; i < positions.size(); i++) {
            undoSnapshot.capture(positions.get(i));
            if (!world.setBlock(positions.get(i), states.get(i), Block.UPDATE_CLIENTS)) return false;
        }
        for (BlockPos pos : positions) {
            BlockState current = world.getBlockState(pos);
            BlockState reconciled = Block.updateFromNeighbourShapes(current, world, pos);
            world.setBlock(pos, reconciled, Block.UPDATE_ALL);
        }
        for (int i = 0; i < positions.size(); i++) {
            if (world.getBlockState(positions.get(i)).getBlock() != states.get(i).getBlock()) return false;
        }
        return true;
    }

    private void snapCloseToTarget(AssistantBot bot, Vec3 targetCenter) {
        var player = bot.getFakePlayer();
        Vec3 currentPos = player.position();
        Vec3 delta = targetCenter.subtract(currentPos);
        double distance = delta.length();

        if (distance <= VISUAL_SNAP_RADIUS) {
            return;
        }

        double step = Math.min(
                distance,
                Math.max(0.0, distance - VISUAL_SNAP_RADIUS)
        );
        if (step <= 0.0) {
            return;
        }

        Vec3 snapped = currentPos.add(delta.normalize().scale(step));
        Vec3 bounded = new Vec3(
                clamp(snapped.x, clearMin.getX() + 0.5, clearMax.getX() + 0.5),
                clamp(snapped.y, clearMin.getY(), clearMax.getY() + 1.0),
                clamp(snapped.z, clearMin.getZ() + 0.5, clearMax.getZ() + 0.5)
        );
        player.snapTo(
                bounded.x,
                bounded.y,
                bounded.z,
                player.getYRot(), player.getXRot()
        );
    }

    private double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private boolean placeBlockServerEnforced(ServerLevel world, BlockPos pos, String blockId) {
        Identifier id = Identifier.tryParse(BlockIdResolver.normalizeBaseId(blockId));
        if (id == null) {
            AssistantMod.LOGGER.warn("Invalid block ID: {}", blockId);
            return false;
        }

        if (!BuiltInRegistries.BLOCK.containsKey(id)) {
            AssistantMod.LOGGER.warn("Unknown block ID (LLM hallucination?): {}", blockId);
            return false;
        }

        Block block = BuiltInRegistries.BLOCK.getValue(id);
        if (block == Blocks.AIR && !id.toString().equals("minecraft:air")) {
            AssistantMod.LOGGER.warn("Unknown block ID (LLM hallucination?): {}", blockId);
            return false;
        }

        BlockState state;
        try {
            state = BlockStateResolver.resolve(block, blockId);
        } catch (IllegalArgumentException e) {
            AssistantMod.LOGGER.warn("Invalid block state '{}': {}", blockId, e.getMessage());
            return false;
        }
        undoSnapshot.capture(pos);
        boolean success = world.setBlock(pos, state, Block.UPDATE_ALL);

        if (success) {
            BlockState actual = world.getBlockState(pos);
            if (actual.getBlock() != block) {
                AssistantMod.LOGGER.warn("Block verification failed at {}: expected {}, got {}",
                        pos, blockId, BuiltInRegistries.BLOCK.getKey(actual.getBlock()));
                return false;
            }
        }

        return success;
    }

    // --- Helpers ---

    private void recordClaimBlocked(BlockPos pos) {
        blockedByClaims.add(pos.immutable());
        if (!loggedClaimBlock) {
            loggedClaimBlock = true;
            AssistantMod.LOGGER.info("Build plan #{} encountered protected claim at {}; skipping protected blocks",
                    planId, pos.toShortString());
        }
    }

    private void sendMessage(AssistantBot bot, String message) {
        ServerPlayer owner = bot.getOwnerPlayer();
        if (owner != null && !owner.hasDisconnected()) {
            owner.sendSystemMessage(Component.literal(message));
        }
    }

    @Override
    public String getStatusString() {
        if (plan == null) {
            return "building: invalid plan #" + planId;
        }
        int blockedCount = blockedByClaims.size();
        String blockedSuffix = blockedCount > 0 ? ", " + blockedCount + " blocked by claims" : "";
        return switch (phase) {
            case WAITING -> "building: starting in " + (waitTicksRemaining * 5 / 20) + "s (plan #" + planId + ")";
            case CLEARING -> {
                int layersTotal = clearMax.getY() - clearMin.getY() + 1;
                int layersCleared = clearMax.getY() - clearCurrentY;
                yield "building: clearing area " + layersCleared + "/" + layersTotal + " layers ("
                        + totalCleared + " blocks removed" + blockedSuffix + ")";
            }
            case PLACING -> {
                int total = sortedBlocks != null ? sortedBlocks.size() : 0;
                yield "building: " + totalPlaced + "/" + total + " blocks placed" + blockedSuffix
                        + " (plan #" + planId + ")";
            }
            case FINALIZING -> "building: finishing connections and orientations (plan #" + planId + ")";
            case DONE -> "building: complete (" + totalPlaced + " placed, " + totalSkipped + " skipped"
                    + blockedSuffix + ")";
        };
    }
}
