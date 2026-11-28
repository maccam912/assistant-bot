package com.assistantbot.compat;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.luckperms.api.LuckPermsProvider;

/**
 * LuckPerms API access, kept in its own class so it is only loaded when LuckPerms is
 * installed ({@link BotLoginPreparation} checks first).
 */
final class LuckPermsCompat {
    private LuckPermsCompat() {}

    /**
     * Loads the bot's LuckPerms user, as LuckPerms normally does during a real player's
     * pre-login, so its JOIN check finds the data and lets the bot in. LuckPerms
     * releases the user again when the bot disconnects.
     */
    static CompletableFuture<Void> loadUser(UUID botUuid, String botName) {
        return LuckPermsProvider.get().getUserManager()
                .loadUser(botUuid, botName)
                .thenAccept(user -> { });
    }
}
