package com.laikaxvi.atmosphere.mc.player;

import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.net.SocketAddress;

/**
 * In-JVM Netty {@link Connection} backed by an {@link EmbeddedChannel} so {@code PlayerList.placeNewPlayer}
 * registers the embodied {@link AtmospherePlayerEntity} as a first-class live {@code ServerPlayer}
 * without opening external sockets or conflicting with other mods' Mixins.
 */
public final class AtmosphereClientConnection extends Connection {

    public AtmosphereClientConnection(PacketFlow flow) {
        super(flow);
        EmbeddedChannel ch = new EmbeddedChannel();
        LocalAddress addr = new LocalAddress("atmosphere-embodied-player");
        for (Field f : Connection.class.getDeclaredFields()) {
            try {
                if (Channel.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    f.set(this, ch);
                } else if (SocketAddress.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    f.set(this, addr);
                }
            } catch (Throwable ignored) {}
        }
    }

    @Override
    public boolean isConnected() {
        return true;
    }

    @Override
    public void send(Packet<?> packet) {
        // Embodied AI lives directly inside the server JVM; outbound client packets are absorbed safely.
    }

    @Override
    public void send(Packet<?> packet, @Nullable PacketSendListener listener) {
        if (listener != null) {
            try { listener.onSuccess(); } catch (Throwable ignored) {}
        }
    }

    @Override
    public void send(Packet<?> packet, @Nullable PacketSendListener listener, boolean flush) {
        if (listener != null) {
            try { listener.onSuccess(); } catch (Throwable ignored) {}
        }
    }

    @Override
    public void setReadOnly() {}

    @Override
    public void handleDisconnection() {}

    @Override
    public void setListenerForServerboundHandshake(PacketListener listener) {}

    @Override
    public <T extends PacketListener> void setupInboundProtocol(ProtocolInfo<T> protocolInfo, T listener) {}
}
