package com.assistantbot.bot;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.function.Consumer;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import org.jetbrains.annotations.Nullable;

/**
 * A no-op ClientConnection for the bot player. All outbound packets are
 * silently dropped. Uses an EmbeddedChannel so isOpen() returns true
 * (required for ender pearls and other mechanics that check connection state).
 *
 * <p>Intercepts server-initiated disconnects (such as vanilla {@code /kick} via
 * RCON or console) so the bot cleanly dismisses itself instead of staying alive
 * after being kicked.
 *
 * Follows the Carpet mod's FakeClientConnection pattern.
 */
public class BotClientConnection extends Connection {
    private final EmbeddedChannel embeddedChannel;
    private volatile @Nullable Consumer<Component> onDisconnectCallback;
    private volatile @Nullable Component pendingDisconnectReason;
    private volatile boolean disconnectRequested;
    private volatile boolean disconnectHandled;

    public BotClientConnection() {
        this(null);
    }

    public BotClientConnection(@Nullable Consumer<Component> onDisconnectCallback) {
        super(PacketFlow.SERVERBOUND);
        this.onDisconnectCallback = onDisconnectCallback;
        // Registering this Connection as the handler of an EmbeddedChannel fires
        // channelActive, which assigns Connection's private channel field. Without
        // a channel, isConnecting() stays true and mods that gate player-data setup
        // on it (e.g. Open Parties and Claims) skip this player, then crash the
        // server ticking a player they never initialized.
        this.embeddedChannel = new EmbeddedChannel(this);
    }

    public void setOnDisconnectCallback(@Nullable Consumer<Component> callback) {
        this.onDisconnectCallback = callback;
    }

    /** Closes the embedded channel during normal despawn without firing kick handling. */
    public void closeSilently() {
        this.disconnectHandled = true;
        if (this.embeddedChannel.isOpen()) {
            this.embeddedChannel.close();
        }
    }

    private void recordDisconnect(Component reason) {
        if (!this.disconnectRequested) {
            this.disconnectRequested = true;
            this.pendingDisconnectReason = reason;
        }
    }

    @Override
    public void setReadOnly() {
    }

    @Override
    public void send(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush) {
        if (packet instanceof ClientboundDisconnectPacket disconnectPacket) {
            recordDisconnect(disconnectPacket.reason());
        }
        // Drop all outbound packets silently
    }

    @Override
    public void disconnect(DisconnectionDetails details) {
        recordDisconnect(details.reason());
        super.disconnect(details);
    }

    @Override
    public void handleDisconnection() {
        if (!this.disconnectRequested || this.disconnectHandled) {
            return;
        }
        this.disconnectHandled = true;
        if (this.embeddedChannel.isOpen()) {
            this.embeddedChannel.close();
        }
        Consumer<Component> callback = this.onDisconnectCallback;
        if (callback != null) {
            Component reason = this.pendingDisconnectReason != null
                    ? this.pendingDisconnectReason
                    : Component.translatable("multiplayer.disconnect.kicked");
            callback.accept(reason);
        }
    }

    @Override
    public void setListenerForServerboundHandshake(PacketListener packetListener) {
    }

    @Override
    public <T extends PacketListener> void setupInboundProtocol(ProtocolInfo<T> state, T packetListener) {
    }
}
