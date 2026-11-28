package com.assistantbot.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.pb4.common.protection.api.CommonProtection;
import eu.pb4.common.protection.api.ProtectionProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ClaimGuardTest {
    private final List<Identifier> registeredProviders = new ArrayList<>();

    private final UUID ownerUuid = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private final UUID otherUuid = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    private final NameAndId ownerIdentity = new NameAndId(ownerUuid, "Alice");
    private final NameAndId otherIdentity = new NameAndId(otherUuid, "Bob");

    private void registerProvider(String path, ProtectionProvider provider) {
        Identifier id = Identifier.fromNamespaceAndPath("assistant_bot_test", path);
        CommonProtection.register(id, provider);
        registeredProviders.add(id);
    }

    @AfterEach
    void cleanupProviders() {
        for (Identifier id : registeredProviders) {
            CommonProtection.remove(id);
        }
        registeredProviders.clear();
    }

    private static ProtectionProvider claimOwnedBy(UUID claimOwner, BlockPos claimedPos) {
        return new ProtectionProvider() {
            @Override
            public boolean isProtected(Level level, BlockPos pos) {
                return claimedPos.equals(pos);
            }

            @Override
            public boolean isAreaProtected(Level level, AABB area) {
                return area.contains(claimedPos.getX() + 0.5, claimedPos.getY() + 0.5, claimedPos.getZ() + 0.5);
            }

            @Override
            public boolean canBreakBlock(Level level, BlockPos pos, NameAndId profile, @Nullable Player player) {
                return !isProtected(level, pos) || claimOwner.equals(profile.id());
            }

            @Override
            public boolean canPlaceBlock(Level level, BlockPos pos, NameAndId profile, @Nullable Player player) {
                return !isProtected(level, pos) || claimOwner.equals(profile.id());
            }

            @Override
            public boolean canInteractBlock(Level level, BlockPos pos, NameAndId profile, @Nullable Player player) {
                return !isProtected(level, pos) || claimOwner.equals(profile.id());
            }
        };
    }

    @Test
    void allowsOwnerEvenWhenOfflineAndBlocksOtherPlayersClaims() {
        BlockPos claimedPos = new BlockPos(10, 64, 20);
        BlockPos wildernessPos = new BlockPos(50, 64, 50);
        registerProvider("flan_like", claimOwnedBy(ownerUuid, claimedPos));

        // Owner is permitted in their own claim even when offline (onlineOwner == null).
        assertTrue(ClaimGuard.checkCommonBreak(null, claimedPos, ownerIdentity, null));
        assertTrue(ClaimGuard.checkCommonPlace(null, claimedPos, ownerIdentity, null));
        assertTrue(ClaimGuard.checkCommonInteractBlock(null, claimedPos, ownerIdentity, null));

        // Another player's bot is blocked from breaking, placing, or opening containers in the claim.
        assertFalse(ClaimGuard.checkCommonBreak(null, claimedPos, otherIdentity, null));
        assertFalse(ClaimGuard.checkCommonPlace(null, claimedPos, otherIdentity, null));
        assertFalse(ClaimGuard.checkCommonInteractBlock(null, claimedPos, otherIdentity, null));

        // Unclaimed wilderness remains allowed for everyone.
        assertTrue(ClaimGuard.checkCommonBreak(null, wildernessPos, otherIdentity, null));
        assertTrue(ClaimGuard.checkCommonPlace(null, wildernessPos, otherIdentity, null));
        assertTrue(ClaimGuard.checkCommonInteractBlock(null, wildernessPos, otherIdentity, null));
    }

    @Test
    void passesOwnerIdentityToProtectionProviders() {
        BlockPos pos = new BlockPos(1, 64, 1);
        AtomicReference<NameAndId> seenProfile = new AtomicReference<>();
        registerProvider("capture", new ProtectionProvider() {
            @Override
            public boolean isProtected(Level level, BlockPos p) {
                return true;
            }

            @Override
            public boolean isAreaProtected(Level level, AABB area) {
                return true;
            }

            @Override
            public boolean canPlaceBlock(Level level, BlockPos p, NameAndId profile, @Nullable Player player) {
                seenProfile.set(profile);
                return ownerUuid.equals(profile.id());
            }
        });

        assertTrue(ClaimGuard.checkCommonPlace(null, pos, ownerIdentity, null));
        assertEquals(ownerIdentity, seenProfile.get());
    }

    @Test
    void deniesWhenAnyRegisteredProviderBlocksAction() {
        BlockPos pos = new BlockPos(5, 64, 5);
        registerProvider("allow_all", claimOwnedBy(ownerUuid, pos));
        registerProvider("deny_other_mod", claimOwnedBy(otherUuid, pos));

        assertFalse(ClaimGuard.checkCommonBreak(null, pos, ownerIdentity, null));
        assertFalse(ClaimGuard.checkCommonPlace(null, pos, ownerIdentity, null));
        assertFalse(ClaimGuard.checkCommonInteractBlock(null, pos, ownerIdentity, null));
    }

    @Test
    void failsClosedWhenProviderThrows() {
        BlockPos pos = new BlockPos(0, 64, 0);
        registerProvider("broken_provider", new ProtectionProvider() {
            @Override
            public boolean isProtected(Level level, BlockPos p) {
                throw new RuntimeException("simulated provider failure");
            }

            @Override
            public boolean isAreaProtected(Level level, AABB area) {
                throw new RuntimeException("simulated provider failure");
            }

            @Override
            public boolean canBreakBlock(Level level, BlockPos p, NameAndId profile, @Nullable Player player) {
                throw new RuntimeException("simulated provider failure");
            }

            @Override
            public boolean canPlaceBlock(Level level, BlockPos p, NameAndId profile, @Nullable Player player) {
                throw new RuntimeException("simulated provider failure");
            }

            @Override
            public boolean canInteractBlock(Level level, BlockPos p, NameAndId profile, @Nullable Player player) {
                throw new RuntimeException("simulated provider failure");
            }

            @Override
            public boolean canDamageEntity(Level level, Entity entity, NameAndId profile, @Nullable Player player) {
                throw new RuntimeException("simulated provider failure");
            }
        });

        assertFalse(ClaimGuard.checkCommonBreak(null, pos, ownerIdentity, null));
        assertFalse(ClaimGuard.checkCommonPlace(null, pos, ownerIdentity, null));
        assertFalse(ClaimGuard.checkCommonInteractBlock(null, pos, ownerIdentity, null));
        assertFalse(ClaimGuard.checkCommonDamageEntity(null, null, ownerIdentity, null));
    }
}
