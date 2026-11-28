package com.assistantbot.compat;

import com.assistantbot.AssistantMod;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Bots join via {@code PlayerList.placeNewPlayer} and never go through the network
 * login phase, which is where some mods load per-player data. Those mods may then
 * refuse the bot when it joins: LuckPerms disconnects any player whose permission
 * data was not loaded during pre-login. This does that loading up front instead.
 */
public final class BotLoginPreparation {
    private static final boolean LUCKPERMS_LOADED = FabricLoader.getInstance().isModLoaded("luckperms");

    private BotLoginPreparation() {}

    /**
     * Returns a future that completes once the bot with this identity can join. It is
     * already complete when no mod needs anything loaded first.
     */
    public static CompletableFuture<Void> prepare(UUID botUuid, String botName) {
        if (!LUCKPERMS_LOADED) {
            return CompletableFuture.completedFuture(null);
        }
        try {
            return LuckPermsCompat.loadUser(botUuid, botName);
        } catch (LinkageError | RuntimeException e) {
            // LuckPerms is present but its API is unusable (incompatible version, not
            // started yet, ...). Try to spawn anyway; if LuckPerms refuses the bot the
            // spawn fails cleanly and the owner is told why.
            AssistantMod.LOGGER.warn("Could not preload LuckPerms data for bot {}; spawning without it", botName, e);
            return CompletableFuture.completedFuture(null);
        }
    }
}
