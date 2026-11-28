package com.assistantbot;

import com.assistantbot.bot.AssistantBot;
import com.assistantbot.bot.BotPlayer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

/**
 * Manages all active assistant bot instances. One bot per player.
 */
public class AssistantManager {
    private static final AssistantManager INSTANCE = new AssistantManager();
    private final Map<UUID, AssistantBot> bots = new LinkedHashMap<>();

    public static AssistantManager getInstance() {
        return INSTANCE;
    }

    public AssistantBot getBot(UUID ownerUuid) {
        return bots.get(ownerUuid);
    }

    public List<AssistantBot> getAllBots() {
        return List.copyOf(bots.values());
    }

    /**
     * Finds an active bot by owner UUID, bot UUID, owner username, or bot display name
     * ({@code Bot_<owner>}). Works regardless of whether the owner is currently online.
     */
    public AssistantBot findBot(String query) {
        return findByQuery(
                bots.values(),
                query,
                AssistantBot::getOwnerUuid,
                AssistantBot::getBotUuid,
                AssistantBot::getOwnerName,
                AssistantBot::getBotName);
    }

    static <T> T findByQuery(
            Collection<T> entries,
            String query,
            Function<T, UUID> ownerUuidFn,
            Function<T, UUID> botUuidFn,
            Function<T, String> ownerNameFn,
            Function<T, String> botNameFn) {
        if (query == null || query.isBlank()) return null;
        String trimmed = query.trim();

        try {
            UUID uuid = UUID.fromString(trimmed);
            for (T entry : entries) {
                if (uuid.equals(ownerUuidFn.apply(entry))) return entry;
            }
            for (T entry : entries) {
                if (uuid.equals(botUuidFn.apply(entry))) return entry;
            }
        } catch (IllegalArgumentException ignored) {
            // Not a UUID — fall through to name matching.
        }

        T caseInsensitiveMatch = null;
        for (T entry : entries) {
            String ownerName = ownerNameFn.apply(entry);
            String botName = botNameFn.apply(entry);
            if (trimmed.equals(ownerName) || trimmed.equals(botName)) {
                return entry;
            }
            if (caseInsensitiveMatch == null
                    && ((ownerName != null && trimmed.equalsIgnoreCase(ownerName))
                    || (botName != null && trimmed.equalsIgnoreCase(botName)))) {
                caseInsensitiveMatch = entry;
            }
        }
        return caseInsensitiveMatch;
    }

    /**
     * Spawns a bot for {@code owner}. Each owner may have at most one bot, and bots
     * can't own bots, so this spawns nothing and returns {@code null} when the owner
     * already has a bot or is itself an assistant bot.
     */
    public @Nullable AssistantBot summon(ServerPlayer owner) {
        if (owner instanceof BotPlayer) {
            return null;
        }
        UUID ownerUuid = owner.getUUID();
        if (bots.containsKey(ownerUuid)) {
            return null;
        }

        Set<String> takenNames = new HashSet<>();
        for (AssistantBot existing : bots.values()) {
            takenNames.add(existing.getBotName().toLowerCase(Locale.ROOT));
        }
        MinecraftServer server = owner.level().getServer();
        if (server != null) {
            for (ServerPlayer online : server.getPlayerList().getPlayers()) {
                takenNames.add(online.getName().getString().toLowerCase(Locale.ROOT));
            }
        }

        AssistantBot bot = new AssistantBot(owner, takenNames);
        bots.put(ownerUuid, bot);
        return bot;
    }

    public void remove(UUID ownerUuid) {
        dismiss(ownerUuid);
    }

    public boolean dismiss(UUID ownerUuid) {
        return dismiss(ownerUuid, null);
    }

    public boolean dismiss(UUID ownerUuid, @Nullable Component disconnectReason) {
        AssistantBot bot = bots.remove(ownerUuid);
        if (bot != null) {
            bot.destroy(disconnectReason);
            return true;
        }
        return false;
    }

    public void removeAll() {
        dismissAll();
    }

    public List<AssistantBot> dismissAll() {
        List<AssistantBot> removed = new ArrayList<>(bots.values());
        bots.clear();
        removed.forEach(AssistantBot::destroy);
        return removed;
    }

    public void tick(MinecraftServer server) {
        if (server.getTickCount() % 5 != 0) return;

        for (AssistantBot bot : new ArrayList<>(bots.values())) {
            bot.tick();
        }
    }

    public boolean hasBot(UUID ownerUuid) {
        return bots.containsKey(ownerUuid);
    }
}
