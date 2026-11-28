package com.assistantbot;

import com.assistantbot.bot.AssistantBot;
import com.assistantbot.bot.BotPlayer;
import com.assistantbot.bot.BotSpawnException;
import com.assistantbot.compat.BotLoginPreparation;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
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
    /** Owners whose bot is waiting for {@link BotLoginPreparation} before it joins. */
    private final Set<UUID> pendingSummons = new HashSet<>();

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
     * Starts summoning a bot for {@code owner}. Each owner may have at most one bot
     * (one that is still joining counts), and bots can't own bots, so this spawns
     * nothing and returns {@code null} in those cases.
     *
     * <p>Otherwise returns a future, completed on the server thread, with the new bot,
     * or exceptionally with a {@link BotSpawnException} if the bot couldn't join. It is
     * usually already complete; it only waits when a mod such as LuckPerms must load
     * the bot's data first (see {@link BotLoginPreparation}).
     */
    public @Nullable CompletableFuture<AssistantBot> summon(ServerPlayer owner) {
        if (owner instanceof BotPlayer) {
            return null;
        }
        UUID ownerUuid = owner.getUUID();
        if (bots.containsKey(ownerUuid) || pendingSummons.contains(ownerUuid)) {
            return null;
        }

        MinecraftServer server = owner.level().getServer();
        UUID botUuid = UUID.randomUUID();
        String botName = AssistantBot.formatBotName(owner.getName().getString(), takenBotNames(server));
        CompletableFuture<Void> ready = BotLoginPreparation.prepare(botUuid, botName);

        CompletableFuture<AssistantBot> result = new CompletableFuture<>();
        if (ready.isDone()) {
            finishSummon(server, ownerUuid, botUuid, botName, ready, result);
            return result;
        }
        pendingSummons.add(ownerUuid);
        ready.whenComplete((ignored, error) -> server.execute(() -> {
            pendingSummons.remove(ownerUuid);
            finishSummon(server, ownerUuid, botUuid, botName, ready, result);
        }));
        return result;
    }

    private void finishSummon(
            MinecraftServer server,
            UUID ownerUuid,
            UUID botUuid,
            String botName,
            CompletableFuture<Void> ready,
            CompletableFuture<AssistantBot> result) {
        try {
            ready.join();
        } catch (RuntimeException e) {
            Throwable cause = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
            AssistantMod.LOGGER.warn("Could not prepare bot {} to join", botName, cause);
            result.completeExceptionally(new BotSpawnException(
                    Component.literal("Could not load the bot's data: " + cause.getMessage()), cause));
            return;
        }

        ServerPlayer owner = server.getPlayerList().getPlayer(ownerUuid);
        if (owner == null || owner.hasDisconnected()) {
            result.completeExceptionally(new BotSpawnException(
                    Component.literal("You left before your bot could join.")));
            return;
        }
        if (bots.containsKey(ownerUuid)) {
            // Unreachable while pendingSummons guards summon(); never replace a bot.
            result.completeExceptionally(new BotSpawnException(
                    Component.literal("You already have a bot.")));
            return;
        }

        try {
            AssistantBot bot = new AssistantBot(owner, botUuid, botName);
            bots.put(ownerUuid, bot);
            result.complete(bot);
        } catch (BotSpawnException e) {
            AssistantMod.LOGGER.warn("Assistant bot {} for {} was refused by the server: {}",
                    botName, owner.getName().getString(), e.getReason().getString());
            result.completeExceptionally(e);
        } catch (RuntimeException e) {
            AssistantMod.LOGGER.error("Failed to spawn assistant bot {}", botName, e);
            result.completeExceptionally(new BotSpawnException(
                    Component.literal("Failed to spawn: " + e.getMessage()), e));
        }
    }

    private Set<String> takenBotNames(@Nullable MinecraftServer server) {
        Set<String> takenNames = new HashSet<>();
        for (AssistantBot existing : bots.values()) {
            takenNames.add(existing.getBotName().toLowerCase(Locale.ROOT));
        }
        if (server != null) {
            for (ServerPlayer online : server.getPlayerList().getPlayers()) {
                takenNames.add(online.getName().getString().toLowerCase(Locale.ROOT));
            }
        }
        return takenNames;
    }

    /** True while a bot for this owner is waiting to join (see {@link #summon}). */
    public boolean isSummoning(UUID ownerUuid) {
        return pendingSummons.contains(ownerUuid);
    }

    /**
     * Bot players on the server that no AssistantBot tracks, e.g. leftovers from a
     * failed spawn. They can't be controlled, so the only thing to do is remove them.
     */
    public List<BotPlayer> findUntrackedBotPlayers(MinecraftServer server) {
        Set<ServerPlayer> tracked = new HashSet<>();
        for (AssistantBot bot : bots.values()) {
            if (bot.getFakePlayer() != null) {
                tracked.add(bot.getFakePlayer());
            }
        }
        List<BotPlayer> untracked = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player instanceof BotPlayer botPlayer && !tracked.contains(botPlayer)) {
                untracked.add(botPlayer);
            }
        }
        return untracked;
    }

    /** Removes every {@link #findUntrackedBotPlayers untracked} bot player and returns their names. */
    public List<String> removeUntrackedBotPlayers(MinecraftServer server) {
        List<String> removed = new ArrayList<>();
        for (BotPlayer botPlayer : findUntrackedBotPlayers(server)) {
            removed.add(botPlayer.getName().getString());
            botPlayer.despawn(Component.literal("Dismissed"));
        }
        return removed;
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
