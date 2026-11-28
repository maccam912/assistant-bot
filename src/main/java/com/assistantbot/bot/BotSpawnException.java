package com.assistantbot.bot;

import net.minecraft.network.chat.Component;

/**
 * Thrown when a bot could not join the server, e.g. because another mod (such as a
 * permissions mod) disconnected it while it was being added to the player list.
 * The bot has already been removed from the server when this is thrown.
 */
public class BotSpawnException extends RuntimeException {
    private final Component reason;

    public BotSpawnException(Component reason) {
        this(reason, null);
    }

    public BotSpawnException(Component reason, Throwable cause) {
        super(reason.getString(), cause);
        this.reason = reason;
    }

    public Component getReason() {
        return reason;
    }
}
