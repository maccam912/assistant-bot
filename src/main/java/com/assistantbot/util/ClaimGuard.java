package com.assistantbot.util;

import com.assistantbot.AssistantMod;
import com.assistantbot.bot.AssistantBot;
import eu.pb4.common.protection.api.CommonProtection;
import net.fabricmc.fabric.api.entity.FakePlayer;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Central claim and protection gate for all world-modifying bot actions.
 *
 * <p>Checks always run under the <strong>owner's identity</strong> (UUID and name),
 * whether the owner is currently online or offline, so a bot can work in unclaimed
 * land and claims where its owner has permission while respecting other players'
 * protected claims.
 *
 * <p>Protection layers checked in order:
 * <ol>
 *   <li>Vanilla world border and spawn protection ({@link ServerLevel#mayInteract}).</li>
 *   <li>Common Protection API ({@link CommonProtection}), which covers Flan, GOML,
 *       FTB Chunks, and other compatible claim mods without event side effects.</li>
 *   <li>Standard Fabric player events ({@link PlayerBlockBreakEvents#BEFORE},
 *       {@link UseBlockCallback#EVENT}, {@link AttackEntityCallback#EVENT}) at
 *       execution time, using an owner-attributed {@link FakePlayer} so mods that
 *       only hook Fabric events (such as Open Parties and Claims) are also respected
 *       without mutating or spamming the real online owner.</li>
 * </ol>
 *
 * <p>All checks fail closed if a protection provider throws unexpectedly.
 */
public final class ClaimGuard {
    private ClaimGuard() {}

    public static boolean canBreakBlock(AssistantBot bot, BlockPos pos, boolean invokeFabricEvents) {
        return bot != null && canBreakBlock(bot, bot.getWorld(), pos, invokeFabricEvents);
    }

    public static boolean canBreakBlock(
            AssistantBot bot,
            ServerLevel world,
            BlockPos pos,
            boolean invokeFabricEvents) {
        if (bot == null || world == null || pos == null) return false;
        try {
            ServerPlayer onlineOwner = bot.getOwnerPlayer();
            if (!checkVanillaInteract(world, pos, bot, onlineOwner)) {
                return false;
            }
            if (!checkCommonBreak(world, pos, bot.getOwnerIdentity(), onlineOwner)) {
                return false;
            }
            if (invokeFabricEvents) {
                BlockState state = world.getBlockState(pos);
                if (!state.isAir()) {
                    BlockEntity blockEntity = world.getBlockEntity(pos);
                    FakePlayer actor = ownerFakePlayer(world, bot);
                    boolean allowed = PlayerBlockBreakEvents.BEFORE.invoker()
                            .beforeBlockBreak(world, actor, pos, state, blockEntity);
                    if (!allowed) {
                        PlayerBlockBreakEvents.CANCELED.invoker()
                                .onBlockBreakCanceled(world, actor, pos, state, blockEntity);
                        return false;
                    }
                }
            }
            return true;
        } catch (Exception e) {
            AssistantMod.LOGGER.warn("Claim break check failed at {}, denying action: {}", pos, e.getMessage());
            return false;
        }
    }

    public static boolean canPlaceBlock(
            AssistantBot bot,
            BlockPos pos,
            @Nullable ItemStack placementStack,
            boolean invokeFabricEvents) {
        return bot != null && canPlaceBlock(bot, bot.getWorld(), pos, placementStack, invokeFabricEvents);
    }

    public static boolean canPlaceBlock(
            AssistantBot bot,
            ServerLevel world,
            BlockPos pos,
            @Nullable ItemStack placementStack,
            boolean invokeFabricEvents) {
        if (bot == null || world == null || pos == null) return false;
        try {
            ServerPlayer onlineOwner = bot.getOwnerPlayer();
            if (!checkVanillaInteract(world, pos, bot, onlineOwner)) {
                return false;
            }
            if (!checkCommonPlace(world, pos, bot.getOwnerIdentity(), onlineOwner)) {
                return false;
            }
            if (invokeFabricEvents) {
                BlockState existing = world.getBlockState(pos);
                // Only dispatch UseBlockCallback when targeting air/replaceable cells so
                // placing over solid blocks cannot accidentally activate interactive blocks.
                if (existing.isAir() || existing.canBeReplaced()) {
                    ItemStack probe = (placementStack != null && !placementStack.isEmpty())
                            ? placementStack.copyWithCount(1)
                            : new ItemStack(Items.STONE);
                    if (!checkFabricUseBlock(world, pos, bot, probe)) {
                        return false;
                    }
                }
            }
            return true;
        } catch (Exception e) {
            AssistantMod.LOGGER.warn("Claim placement check failed at {}, denying action: {}", pos, e.getMessage());
            return false;
        }
    }

    /**
     * Checks permission to set a block at {@code pos} (such as during a build or undo).
     * When {@code pos} currently contains a non-air block, requires both break and place
     * permissions so existing protected blocks cannot be overwritten.
     */
    public static boolean canPlaceOrReplaceBlock(AssistantBot bot, BlockPos pos, boolean invokeFabricEvents) {
        return bot != null && canPlaceOrReplaceBlock(bot, bot.getWorld(), pos, invokeFabricEvents);
    }

    public static boolean canPlaceOrReplaceBlock(
            AssistantBot bot,
            ServerLevel world,
            BlockPos pos,
            boolean invokeFabricEvents) {
        if (bot == null || world == null || pos == null) return false;
        BlockState existing = world.getBlockState(pos);
        if (!existing.isAir() && !canBreakBlock(bot, world, pos, invokeFabricEvents)) {
            return false;
        }
        return canPlaceBlock(bot, world, pos, null, invokeFabricEvents);
    }

    public static boolean canInteractBlock(AssistantBot bot, BlockPos pos, boolean invokeFabricEvents) {
        return bot != null && canInteractBlock(bot, bot.getWorld(), pos, invokeFabricEvents);
    }

    public static boolean canInteractBlock(
            AssistantBot bot,
            ServerLevel world,
            BlockPos pos,
            boolean invokeFabricEvents) {
        if (bot == null || world == null || pos == null) return false;
        try {
            ServerPlayer onlineOwner = bot.getOwnerPlayer();
            if (!checkVanillaInteract(world, pos, bot, onlineOwner)) {
                return false;
            }
            if (!checkCommonInteractBlock(world, pos, bot.getOwnerIdentity(), onlineOwner)) {
                return false;
            }
            if (invokeFabricEvents && !checkFabricUseBlock(world, pos, bot, ItemStack.EMPTY)) {
                return false;
            }
            return true;
        } catch (Exception e) {
            AssistantMod.LOGGER.warn("Claim interact check failed at {}, denying action: {}", pos, e.getMessage());
            return false;
        }
    }

    public static boolean canInteractEntity(AssistantBot bot, Entity entity) {
        if (bot == null || entity == null) return false;
        ServerLevel world = bot.getWorld();
        if (world == null) return false;
        try {
            if (!world.getWorldBorder().isWithinBounds(entity.blockPosition())) {
                return false;
            }
            return checkCommonInteractEntity(world, entity, bot.getOwnerIdentity(), bot.getOwnerPlayer());
        } catch (Exception e) {
            AssistantMod.LOGGER.warn("Claim entity interact check failed, denying action: {}", e.getMessage());
            return false;
        }
    }

    public static boolean canDamageEntity(AssistantBot bot, Entity entity, boolean invokeFabricEvents) {
        if (bot == null || entity == null) return false;
        ServerLevel world = bot.getWorld();
        if (world == null) return false;
        try {
            if (!world.getWorldBorder().isWithinBounds(entity.blockPosition())) {
                return false;
            }
            if (requiresCommonDamageCheck(entity)
                    && !checkCommonDamageEntity(world, entity, bot.getOwnerIdentity(), bot.getOwnerPlayer())) {
                return false;
            }
            if (invokeFabricEvents) {
                FakePlayer actor = ownerFakePlayer(world, bot);
                InteractionResult result = AttackEntityCallback.EVENT.invoker()
                        .interact(actor, world, InteractionHand.MAIN_HAND, entity, new EntityHitResult(entity));
                if (result == InteractionResult.FAIL) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            AssistantMod.LOGGER.warn("Claim entity damage check failed, denying action: {}", e.getMessage());
            return false;
        }
    }

    /** Fires {@link PlayerBlockBreakEvents#AFTER} under the owner's fake player after a block is broken. */
    public static void notifyBlockBroken(
            AssistantBot bot,
            ServerLevel world,
            BlockPos pos,
            BlockState state,
            @Nullable BlockEntity blockEntity) {
        if (bot == null || world == null || pos == null || state == null) return;
        try {
            FakePlayer actor = ownerFakePlayer(world, bot);
            PlayerBlockBreakEvents.AFTER.invoker().afterBlockBreak(world, actor, pos, state, blockEntity);
        } catch (Exception e) {
            AssistantMod.LOGGER.warn("Post-break notification failed at {}: {}", pos, e.getMessage());
        }
    }

    // --- Layer helpers (package-private for direct unit testing) ---

    static boolean requiresCommonDamageCheck(Entity entity) {
        // Unnamed hostile monsters are generally attackable in claim mods (for example,
        // Flan's live AttackEntity handling exempts Enemy mobs while its CommonProtection
        // bridge falls through to HURTANIMAL). Protect all non-hostiles and custom-named mobs.
        return !(entity instanceof Enemy) || entity.hasCustomName();
    }

    static boolean checkCommonBreak(
            Level level,
            BlockPos pos,
            NameAndId ownerIdentity,
            @Nullable Player onlineOwner) {
        try {
            return CommonProtection.canBreakBlock(level, pos, ownerIdentity, onlineOwner);
        } catch (Exception e) {
            AssistantMod.LOGGER.warn("CommonProtection break check threw at {}, denying: {}", pos, e.getMessage());
            return false;
        }
    }

    static boolean checkCommonPlace(
            Level level,
            BlockPos pos,
            NameAndId ownerIdentity,
            @Nullable Player onlineOwner) {
        try {
            return CommonProtection.canPlaceBlock(level, pos, ownerIdentity, onlineOwner);
        } catch (Exception e) {
            AssistantMod.LOGGER.warn("CommonProtection place check threw at {}, denying: {}", pos, e.getMessage());
            return false;
        }
    }

    static boolean checkCommonInteractBlock(
            Level level,
            BlockPos pos,
            NameAndId ownerIdentity,
            @Nullable Player onlineOwner) {
        try {
            return CommonProtection.canInteractBlock(level, pos, ownerIdentity, onlineOwner);
        } catch (Exception e) {
            AssistantMod.LOGGER.warn("CommonProtection interact check threw at {}, denying: {}", pos, e.getMessage());
            return false;
        }
    }

    static boolean checkCommonInteractEntity(
            Level level,
            Entity entity,
            NameAndId ownerIdentity,
            @Nullable Player onlineOwner) {
        try {
            return CommonProtection.canInteractEntity(level, entity, ownerIdentity, onlineOwner);
        } catch (Exception e) {
            AssistantMod.LOGGER.warn("CommonProtection entity interact check threw, denying: {}", e.getMessage());
            return false;
        }
    }

    static boolean checkCommonDamageEntity(
            Level level,
            Entity entity,
            NameAndId ownerIdentity,
            @Nullable Player onlineOwner) {
        try {
            return CommonProtection.canDamageEntity(level, entity, ownerIdentity, onlineOwner);
        } catch (Exception e) {
            AssistantMod.LOGGER.warn("CommonProtection entity damage check threw, denying: {}", e.getMessage());
            return false;
        }
    }

    private static boolean checkVanillaInteract(
            ServerLevel world,
            BlockPos pos,
            AssistantBot bot,
            @Nullable ServerPlayer onlineOwner) {
        if (!world.getWorldBorder().isWithinBounds(pos)) {
            return false;
        }
        ServerPlayer actor = onlineOwner != null ? onlineOwner : ownerFakePlayer(world, bot);
        return world.mayInteract(actor, pos);
    }

    private static boolean checkFabricUseBlock(
            ServerLevel world,
            BlockPos pos,
            AssistantBot bot,
            ItemStack probeItem) {
        FakePlayer actor = ownerFakePlayer(world, bot);
        ItemStack previous = actor.getMainHandItem();
        try {
            actor.setItemInHand(InteractionHand.MAIN_HAND, probeItem);
            BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
            InteractionResult result = UseBlockCallback.EVENT.invoker()
                    .interact(actor, world, InteractionHand.MAIN_HAND, hit);
            return result != InteractionResult.FAIL;
        } finally {
            actor.setItemInHand(InteractionHand.MAIN_HAND, previous);
        }
    }

    private static FakePlayer ownerFakePlayer(ServerLevel world, AssistantBot bot) {
        return FakePlayer.get(world, bot.getOwnerFakeProfile());
    }
}
