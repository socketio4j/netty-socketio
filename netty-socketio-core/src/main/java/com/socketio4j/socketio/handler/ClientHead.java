/**
 * Copyright (c) 2025 The Socketio4j Project
 * Parent project : Copyright (c) 2012-2025 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.socketio4j.socketio.handler;

import java.io.IOException;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.socketio4j.socketio.Configuration;
import com.socketio4j.socketio.DisconnectableHub;
import com.socketio4j.socketio.HandshakeData;
import com.socketio4j.socketio.Transport;
import com.socketio4j.socketio.ack.AckManager;
import com.socketio4j.socketio.annotation.Internal;
import com.socketio4j.socketio.messages.OutPacketMessage;
import com.socketio4j.socketio.namespace.Namespace;
import com.socketio4j.socketio.protocol.EngineIOVersion;
import com.socketio4j.socketio.protocol.Packet;
import com.socketio4j.socketio.protocol.PacketType;
import com.socketio4j.socketio.scheduler.CancelableScheduler;
import com.socketio4j.socketio.scheduler.SchedulerKey;
import com.socketio4j.socketio.scheduler.SchedulerKey.Type;
import com.socketio4j.socketio.store.Store;
import com.socketio4j.socketio.store.StoreFactory;
import com.socketio4j.socketio.transport.NamespaceClient;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.util.AttributeKey;

@Internal
public class ClientHead {

    private static final Logger log = LoggerFactory.getLogger(ClientHead.class);
    private static final long DEFAULT_MIN_BINARY_PACKET_PAYLOAD_LENGTH = 4L * 1024L * 1024L;
    private static final long DEFAULT_BINARY_PACKET_TIMEOUT_MS = 60000L;

    public static final AttributeKey<ClientHead> CLIENT = AttributeKey.<ClientHead>valueOf("client");

    private final AtomicBoolean disconnected = new AtomicBoolean();
    private final AtomicBoolean pollingPostActive = new AtomicBoolean();
    private final AtomicBoolean upgradeInProgress = new AtomicBoolean();
    private final AtomicBoolean probePongComplete = new AtomicBoolean();
    private final Map<Namespace, NamespaceClient> namespaceClients = new ConcurrentHashMap<>();
    private final Map<Transport, TransportState> channels = new HashMap<Transport, TransportState>(2);
    private final HandshakeData handshakeData;
    private final UUID sessionId;

    private final EngineIOVersion engineIOVersion;

    private final Store store;
    private final DisconnectableHub disconnectableHub;
    private final AckManager ackManager;
    private ClientsBox clientsBox;
    private final CancelableScheduler scheduler;
    private final Configuration configuration;

    private static final class PendingBinaryPacket {
        private final Packet packet;
        private final ByteBuf source;
        private final AtomicLong accumulatedBytes;

        private PendingBinaryPacket(Packet packet, ByteBuf source) {
            this.packet = packet;
            this.source = source;
            long initialBytes = 0L;
            if (source != null) {
                initialBytes = source.readableBytes();
            }
            this.accumulatedBytes = new AtomicLong(initialBytes);
        }
    }

    private final AtomicReference<PendingBinaryPacket> pendingBinaryPacket = new AtomicReference<>();

    // TODO use lazy set
    private volatile Transport currentTransport;

    public ClientHead(UUID sessionId, AckManager ackManager, DisconnectableHub disconnectable,
                      StoreFactory storeFactory, HandshakeData handshakeData, ClientsBox clientsBox, Transport transport, CancelableScheduler scheduler,
                      Configuration configuration, Map<String, List<String>> params) {
        this.sessionId = sessionId;
        this.ackManager = ackManager;
        this.disconnectableHub = disconnectable;
        this.store = storeFactory.createStore(sessionId);
        this.handshakeData = handshakeData;
        this.clientsBox = clientsBox;
        this.currentTransport = transport;
        this.scheduler = scheduler;
        this.configuration = configuration;

        channels.put(Transport.POLLING, new TransportState());
        channels.put(Transport.WEBSOCKET, new TransportState());

        List<String> versions = params.getOrDefault(EngineIOVersion.EIO, new ArrayList<>());
        if (versions.isEmpty()) {
            engineIOVersion = EngineIOVersion.V4;
        } else {
            engineIOVersion = EngineIOVersion.fromValue(versions.get(0));
        }
    }

    public void bindChannel(Channel channel, Transport transport) {
        if (!isConnected()) {
            return;
        }
        log.debug("binding channel: {} to transport: {}", channel, transport);

        TransportState state = channels.get(transport);
        Channel prevChannel = state.update(channel);
        if (prevChannel != null) {
            clientsBox.remove(prevChannel);
        }
        clientsBox.add(channel, this);
        if (!isConnected()) {
            clientsBox.remove(channel);
            state.compareAndSet(channel, null);
            return;
        }
        if (channel.isWritable()) {
            sendPackets(transport, channel);
        }
    }

    /**
     * Binds the outstanding long-poll response, rejecting a second concurrent
     * GET instead of replacing the first response channel.
     */
    public boolean tryBindPollingChannel(Channel channel) {
        return tryBindChannel(channel, Transport.POLLING);
    }

    /** Engine.IO permits only one WebSocket connection for a session. */
    public boolean tryBindWebSocketChannel(Channel channel) {
        return tryBindChannel(channel, Transport.WEBSOCKET);
    }

    private boolean tryBindChannel(Channel channel, Transport transport) {
        if (!isConnected()) {
            return false;
        }

        TransportState state = channels.get(transport);
        for (;;) {
            Channel current = state.getChannel();
            if (current != null && current != channel && current.isActive()) {
                if (transport != Transport.POLLING
                        || current.attr(EncoderHandler.WRITE_ONCE).get() == null) {
                    return false;
                }
                // Previous polling response has already been written to this channel;
                // it is no longer waiting for packets and is closing. Allow rebinding.
            }
            if (!state.compareAndSet(current, channel)) {
                continue;
            }

            log.debug("binding channel: {} to transport: {}", channel, transport);
            if (current != null) {
                clientsBox.remove(current);
            }
            clientsBox.add(channel, this);
            if (!isConnected()) {
                clientsBox.remove(channel);
                state.compareAndSet(channel, null);
                return false;
            }
            if (channel.isWritable()) {
                sendPackets(transport, channel);
            }
            return true;
        }
    }

    /** Engine.IO permits only one polling POST to be active for a session. */
    public boolean tryAcquirePollingPost() {
        return pollingPostActive.compareAndSet(false, true);
    }

    public void releasePollingPost() {
        pollingPostActive.set(false);
    }

    public void releasePollingChannel(Channel channel) {
        try {
            if (channels.get(Transport.POLLING).compareAndSet(channel, null)) {
                clientsBox.remove(channel);
            }
        } catch (Exception e) {
            log.error("Failed to release polling channel for session: {}", sessionId, e);
        }
    }

    public String getOrigin() {
        return handshakeData.getHttpHeaders().get(HttpHeaderNames.ORIGIN);
    }

    public @Nullable ChannelFuture send(Packet packet) {
        return send(packet, getCurrentTransport());
    }

    public void cancelPing() {
        try {
            SchedulerKey key = new SchedulerKey(Type.PING, sessionId);
            scheduler.cancel(key);
        } catch (Exception e) {
            log.error("Failed to cancel ping task for session: {}", sessionId, e);
        }
    }
    public void cancelPingTimeout() {
        try {
            SchedulerKey key = new SchedulerKey(Type.PING_TIMEOUT, sessionId);
            scheduler.cancel(key);
        } catch (Exception e) {
            log.error("Failed to cancel ping timeout task for session: {}", sessionId, e);
        }
    }

    public void schedulePing() {
        cancelPing();
        final SchedulerKey key = new SchedulerKey(Type.PING, sessionId);
        scheduler.schedule(key, () -> {
            ClientHead client = clientsBox.get(sessionId);
            if (client != null) {
                EngineIOVersion version = client.getEngineIOVersion();
                //only send ping packet for engine.io version 4
                if (EngineIOVersion.V4.equals(version)) {
                    client.send(new Packet(PacketType.PING));
                }
                schedulePing();
            }
        }, configuration.getPingInterval(), TimeUnit.MILLISECONDS);
    }

    /** Executes schedule ping timeout. */
    public void schedulePingTimeout() {
        cancelPingTimeout();
        SchedulerKey key = new SchedulerKey(Type.PING_TIMEOUT, sessionId);
        scheduler.schedule(key, () -> {
            ClientHead client = clientsBox.get(sessionId);
            if (client != null) {
                client.disconnect();
                log.debug("{} removed due to ping timeout", sessionId);
            }
        }, configuration.getPingTimeout() + configuration.getPingInterval(), TimeUnit.MILLISECONDS);
    }

    public @Nullable ChannelFuture send(Packet packet, Transport transport) {
        if (!isConnected() && packet.getSubType() != PacketType.DISCONNECT) {
            return null;
        }
        TransportState state = channels.get(transport);
        if (state == null) {
            return null;
        }

        Queue<Packet> queue = state.getPacketsQueue();
        int maxPending = configuration.getMaxPendingPackets();
        if (maxPending > 0 && queue.size() >= maxPending) {
            log.warn("Session {} exceeded max pending packets ({}) on transport {}; disconnecting slow consumer",
                    sessionId, maxPending, transport);
            disconnect();
            return null;
        }

        queue.add(packet);
        if (!isConnected() && packet.getSubType() != PacketType.DISCONNECT) {
            queue.remove(packet);
            return null;
        }

        Channel channel = state.getChannel();
        if (channel == null
                || (transport == Transport.POLLING && channel.attr(EncoderHandler.WRITE_ONCE).get() != null)) {
            return null;
        }

        if (!channel.isWritable()) {
            if (log.isDebugEnabled()) {
                log.debug("Channel {} is not writable for session {}, holding packet in queue", channel, sessionId);
            }
            return null;
        }

        return sendPackets(transport, channel);
    }

    public @Nullable ChannelFuture flush(Transport transport) {
        TransportState state = channels.get(transport);
        if (state == null) {
            return null;
        }
        Queue<Packet> queue = state.getPacketsQueue();
        if (queue.isEmpty()) {
            return null;
        }
        Channel channel = state.getChannel();
        if (channel == null || !channel.isWritable()
                || (transport == Transport.POLLING && channel.attr(EncoderHandler.WRITE_ONCE).get() != null)) {
            return null;
        }
        return sendPackets(transport, channel);
    }

    private ChannelFuture sendPackets(Transport transport, Channel channel) {
        return channel.writeAndFlush(new OutPacketMessage(this, transport));
    }

    public void removeNamespaceClient(NamespaceClient client) {
        namespaceClients.remove(client.getNamespace());
        // A Socket.IO namespace disconnect does not necessarily close the
        // underlying Engine.IO session. Keep its SID registered until the
        // transport closes so a polling client can finish its final request
        // without receiving a spurious "Session ID unknown" response.
    }

    public NamespaceClient getChildClient(Namespace namespace) {
        return namespaceClients.get(namespace);
    }

    public NamespaceClient addNamespaceClient(Namespace namespace) {
        NamespaceClient client = new NamespaceClient(this, namespace);
        return addNamespaceClient(client);
    }

    /**
     * Registers a namespace client after protocol-level validation has succeeded.
     * A Socket.IO v3/v4 CONNECT (wire protocol v5) carrying authentication
     * data must not become visible to namespace listeners before that
     * authentication has been accepted.
     */
    public NamespaceClient addNamespaceClient(NamespaceClient client) {
        NamespaceClient existing = namespaceClients.putIfAbsent(client.getNamespace(), client);
        if (existing != null) {
            return existing;
        }
        client.getNamespace().addClient(client);
        return client;
    }

    public Set<Namespace> getNamespaces() {
        return namespaceClients.keySet();
    }

    public boolean isConnected() {
        return !disconnected.get();
    }

    private final List<PollFlushedListener> pollFlushedListeners = new CopyOnWriteArrayList<>();
    private final AtomicLong pollFlushTimeoutSequence = new AtomicLong();

    public boolean hasPollFlushedListeners() {
        return !pollFlushedListeners.isEmpty();
    }

    public void onPollFlushed(Runnable listener, long gracePeriodMs) {
        if (!isConnected()) {
            listener.run();
            return;
        }

        SchedulerKey timeoutKey = null;
        if (gracePeriodMs > 0 && scheduler != null) {
            timeoutKey = new SchedulerKey(SchedulerKey.Type.POLL_FLUSH_TIMEOUT,
                    sessionId.toString() + ":" + pollFlushTimeoutSequence.incrementAndGet());
        }
        PollFlushedListener pollFlushedListener = new PollFlushedListener(listener, timeoutKey);
        pollFlushedListeners.add(pollFlushedListener);

        if (timeoutKey != null) {
            scheduler.schedule(timeoutKey, () -> {
                if (pollFlushedListeners.remove(pollFlushedListener)) {
                    log.debug("Polling disconnect grace period expired for session {}, executing deferred cleanup", sessionId);
                    listener.run();
                }
            }, gracePeriodMs, TimeUnit.MILLISECONDS);
        }
    }

    public void notifyPollFlushed() {
        if (!pollFlushedListeners.isEmpty()) {
            List<PollFlushedListener> listeners = new ArrayList<>(pollFlushedListeners);
            for (PollFlushedListener pollFlushedListener : listeners) {
                if (!pollFlushedListeners.remove(pollFlushedListener)) {
                    continue;
                }
                if (pollFlushedListener.timeoutKey != null && scheduler != null) {
                    scheduler.cancel(pollFlushedListener.timeoutKey);
                }
                try {
                    pollFlushedListener.listener.run();
                } catch (Exception e) {
                    log.error("Error executing poll flushed listener for session {}", sessionId, e);
                }
            }
        }
    }

    private static final class PollFlushedListener {
        private final Runnable listener;
        private final SchedulerKey timeoutKey;

        private PollFlushedListener(Runnable listener, SchedulerKey timeoutKey) {
            this.listener = listener;
            this.timeoutKey = timeoutKey;
        }
    }

    public void onChannelDisconnect() {
        if (!disconnected.compareAndSet(false, true)) {
            return;
        }
        cleanupDisconnectedSession(null);
    }

    private void cleanupDisconnectedSession(Transport deferredCloseTransport) {
        Queue<Packet> deferredQueue = null;
        if (deferredCloseTransport != null) {
            deferredQueue = channels.get(deferredCloseTransport).getPacketsQueue();
        }
        for (Transport transport : Transport.values()) {
            TransportState state = channels.get(transport);
            if (state.getPacketsQueue() != deferredQueue) {
                state.clearPacketsQueue();
            }
            Channel channel = state.getChannel();
            if (channel != null && state.compareAndSet(channel, null)) {
                clientsBox.remove(channel);
                if (transport == Transport.WEBSOCKET && transport != deferredCloseTransport && channel.isOpen()) {
                    channel.close();
                }
            }
        }

        notifyPollFlushed();
        cancelPing();
        cancelPingTimeout();
        clearPendingBinaryPacket();

        for (NamespaceClient client : new ArrayList<>(namespaceClients.values())) {
            client.onDisconnect();
        }
        // Namespace teardown and Engine.IO teardown are separate. Once the
        // transport closes, remove the head whether or not it had namespaces
        // when disconnect processing began.
        disconnectableHub.onDisconnect(this);
    }

    /**
     * Terminates an Engine.IO session because a Socket.IO protocol violation
     * occurred. A polling GET can bind in parallel with the POST that carried
     * the invalid packet, so queue a transport CLOSE before unregistering the
     * session. This guarantees that such a poll is completed rather than
     * remaining open after the session has been removed.
     */
    public void disconnectWithProtocolClose() {
        if (!disconnected.compareAndSet(false, true)) {
            return;
        }

        Transport closeTransport = currentTransport;
        TransportState state = channels.get(closeTransport);
        Channel closeChannel = state.getChannel();
        ChannelFuture future = null;
        if (closeChannel != null && closeChannel.isActive() && closeChannel.isWritable()
                && (closeTransport != Transport.POLLING
                        || closeChannel.attr(EncoderHandler.WRITE_ONCE).get() == null)) {
            state.getPacketsQueue().add(new Packet(PacketType.CLOSE));
            future = sendPackets(closeTransport, closeChannel);
        }
        Transport deferredTransport = null;
        if (future != null) {
            deferredTransport = closeTransport;
        }
        cleanupDisconnectedSession(deferredTransport);

        if (future != null) {
            future.addListener((ChannelFutureListener) f -> {
                state.clearPacketsQueue();
                f.channel().close();
            });
        }
    }

    public void releaseTransport(Transport transport, Channel channel) {
        if (channels.get(transport).compareAndSet(channel, null)) {
            clientsBox.remove(channel);
        }
    }

    public HandshakeData getHandshakeData() {
        return handshakeData;
    }

    public AckManager getAckManager() {
        return ackManager;
    }

    public UUID getSessionId() {
        return sessionId;
    }

    public SocketAddress getRemoteAddress() {
        return handshakeData.getAddress();
    }

    public void disconnect() {
        if (!disconnected.compareAndSet(false, true)) {
            return;
        }
        Transport closeTransport = getCurrentTransport();
        TransportState state = channels.get(closeTransport);
        ChannelFuture future = null;
        if (state != null) {
            int maxPending = configuration.getMaxPendingPackets();
            if (maxPending <= 0 || state.getPacketsQueue().size() < maxPending) {
                Packet packet = new Packet(PacketType.MESSAGE);
                packet.setSubType(PacketType.DISCONNECT);
                future = send(packet, closeTransport);
            }
        }
        Transport deferredTransport = null;
        if (future != null) {
            deferredTransport = closeTransport;
        }

        cleanupDisconnectedSession(deferredTransport);

        if (future != null) {
            final TransportState finalState = state;
            future.addListener((ChannelFutureListener) f -> {
                if (finalState != null) {
                    finalState.clearPacketsQueue();
                }
                f.channel().close();
            });
        }
    }

    public boolean isChannelOpen() {
        for (TransportState state : channels.values()) {
            Channel channel = state.getChannel();
            if (channel != null && channel.isActive()) {
                return true;
            }
        }
        return false;
    }

    public Store getStore() {
        return store;
    }

    public boolean isTransportChannel(Channel channel, Transport transport) {
        Channel current = channels.get(transport).getChannel();
        return current != null && current.equals(channel);
    }

    public void beginUpgrade() {
        probePongComplete.set(false);
        upgradeInProgress.set(true);
    }

    public void completeProbePong() {
        probePongComplete.set(true);
    }

    public boolean isProbePongComplete() {
        return upgradeInProgress.get() && probePongComplete.get();
    }

    public void failUpgrade() {
        upgradeInProgress.set(false);
        probePongComplete.set(false);
    }

    public boolean isUpgradeInProgress() {
        return upgradeInProgress.get();
    }

    public void upgradeCurrentTransport(Transport currentTransport) {
        failUpgrade();
        TransportState state = channels.get(currentTransport);
        for (Entry<Transport, TransportState> entry : channels.entrySet()) {
            if (!entry.getKey().equals(currentTransport)) {
                Queue<Packet> queue = entry.getValue().getPacketsQueue();
                // NOOP only releases the old polling transport. Once the client
                // has selected the new transport it must not be replayed over it.
                queue.removeIf(packet -> packet.getType() == PacketType.NOOP);
                state.setPacketsQueue(queue);
                this.currentTransport = currentTransport;
                log.debug("Transport upgraded to: {} for: {}", currentTransport, sessionId);
                break;
            }
        }
        Channel channel = state.getChannel();
        if (channel != null && channel.isWritable()) {
            sendPackets(currentTransport, channel);
        }
    }

    public Transport getCurrentTransport() {
        return currentTransport;
    }

    public Queue<Packet> getPacketsQueue(Transport transport) {
        return channels.get(transport).getPacketsQueue();
    }


    public Packet getLastBinaryPacket() {
        PendingBinaryPacket current = pendingBinaryPacket.get();
        if (current != null) {
            return current.packet;
        }
        return null;
    }

    public ByteBuf getLastBinaryPacketSource() {
        PendingBinaryPacket current = pendingBinaryPacket.get();
        if (current != null) {
            return current.source;
        }
        return null;
    }

    public void setPendingBinaryPacket(@NotNull Packet packet, @NotNull ByteBuf source) {
        PendingBinaryPacket next = new PendingBinaryPacket(packet, source);
        PendingBinaryPacket prev = pendingBinaryPacket.getAndSet(next);
        if (prev != null) {
            boolean releaseSource = prev.source != source;
            boolean releaseAttachments = prev.packet != packet;
            releasePendingBinaryPacket(prev, releaseSource, releaseAttachments);
        }
        scheduleBinaryPacketTimeout(next);
    }

    public void clearPendingBinaryPacket() {
        cancelBinaryPacketTimeout();
        PendingBinaryPacket prev = pendingBinaryPacket.getAndSet(null);
        if (prev != null) {
            boolean releaseAttachments = prev.packet != null && !prev.packet.isAttachmentsLoaded();
            releasePendingBinaryPacket(prev, true, releaseAttachments);
        }
    }

    public void recordBinaryAttachmentBytes(int attachmentBytes) throws IOException {
        if (attachmentBytes < 0) {
            return;
        }
        PendingBinaryPacket current = pendingBinaryPacket.get();
        if (current == null) {
            return;
        }
        long totalBytes = current.accumulatedBytes.addAndGet(attachmentBytes);
        long maxAllowedBytes = resolveMaxBinaryPacketPayloadLength();
        if (totalBytes > maxAllowedBytes) {
            cancelBinaryPacketTimeout();
            if (pendingBinaryPacket.compareAndSet(current, null)) {
                releasePendingBinaryPacket(current, true, true);
            }
            throw new IOException("Cumulative binary packet payload (" + totalBytes
                    + " bytes) exceeds maximum allowed limit (" + maxAllowedBytes + " bytes)");
        }
    }

    private long resolveMaxBinaryPacketPayloadLength() {
        if (configuration == null) {
            return DEFAULT_MIN_BINARY_PACKET_PAYLOAD_LENGTH;
        }
        int configured = configuration.getMaxBinaryPacketPayloadLength();
        if (configured > 0) {
            return configured;
        }
        long maxSinglePayload = Math.max(
                (long) configuration.getMaxFramePayloadLength(),
                (long) configuration.getMaxHttpContentLength());
        return Math.max(DEFAULT_MIN_BINARY_PACKET_PAYLOAD_LENGTH, maxSinglePayload * 2L);
    }

    private long resolveBinaryPacketTimeoutMs() {
        if (configuration == null) {
            return DEFAULT_BINARY_PACKET_TIMEOUT_MS;
        }
        int configured = configuration.getBinaryPacketTimeout();
        if (configured > 0) {
            return configured;
        }
        int pingTimeout = configuration.getPingTimeout();
        if (pingTimeout > 0) {
            return pingTimeout;
        }
        return DEFAULT_BINARY_PACKET_TIMEOUT_MS;
    }

    private void scheduleBinaryPacketTimeout(final PendingBinaryPacket expected) {
        if (scheduler == null) {
            return;
        }
        final SchedulerKey key = new SchedulerKey(Type.BINARY_PACKET_TIMEOUT, sessionId);
        scheduler.cancel(key);
        long timeoutMs = resolveBinaryPacketTimeoutMs();
        if (timeoutMs <= 0L) {
            return;
        }
        scheduler.schedule(key, new Runnable() {
            @Override
            public void run() {
                if (pendingBinaryPacket.compareAndSet(expected, null)) {
                    log.debug("Discarding timed-out incomplete binary packet for session: {}", sessionId);
                    releasePendingBinaryPacket(expected, true, true);
                }
            }
        }, timeoutMs, TimeUnit.MILLISECONDS);
    }

    private void cancelBinaryPacketTimeout() {
        if (scheduler != null) {
            scheduler.cancel(new SchedulerKey(Type.BINARY_PACKET_TIMEOUT, sessionId));
        }
    }

    private static void releasePendingBinaryPacket(PendingBinaryPacket pending,
                                                   boolean releaseSource,
                                                   boolean releaseAttachments) {
        if (releaseSource && pending.source != null && pending.source.refCnt() > 0) {
            pending.source.release();
        }
        if (releaseAttachments && pending.packet != null) {
            List<ByteBuf> attachments = pending.packet.getAttachments();
            for (int i = 0; i < attachments.size(); i++) {
                ByteBuf attachment = attachments.get(i);
                if (attachment != null && attachment.refCnt() > 0) {
                    attachment.release();
                }
            }
            attachments.clear();
        }
    }

    public EngineIOVersion getEngineIOVersion() {
        return engineIOVersion;
    }

    /**
     * Returns true if and only if the I/O thread will perform the requested write operation immediately.
     * Any write requests made when this method returns false are queued until the I/O thread is ready to process the queued write requests.
     * @return
     */
    public boolean isWritable() {
        return isWritable(getCurrentTransport());
    }

    public boolean isWritable(Transport transport) {
        TransportState state = channels.get(transport);
        if (state == null) {
            return false;
        }
        Channel channel = state.getChannel();
        return channel != null && channel.isWritable();
    }
}
