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
import java.util.HashMap;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.socketio4j.socketio.Configuration;
import com.socketio4j.socketio.DisconnectableHub;
import com.socketio4j.socketio.HandshakeData;
import com.socketio4j.socketio.Transport;
import com.socketio4j.socketio.ack.AckManager;
import com.socketio4j.socketio.messages.OutPacketMessage;
import com.socketio4j.socketio.namespace.Namespace;
import com.socketio4j.socketio.protocol.JacksonJsonSupport;
import com.socketio4j.socketio.protocol.Packet;
import com.socketio4j.socketio.protocol.PacketDecoder;
import com.socketio4j.socketio.protocol.PacketType;
import com.socketio4j.socketio.scheduler.CancelableScheduler;
import com.socketio4j.socketio.scheduler.SchedulerKey;
import com.socketio4j.socketio.store.StoreFactory;
import com.socketio4j.socketio.transport.NamespaceClient;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.Attribute;
import io.netty.util.CharsetUtil;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ClientHeadTest {

    private ClientHead clientHead;
    private AckManager ackManager;
    private DisconnectableHub disconnectableHub;
    private StoreFactory storeFactory;
    private HandshakeData handshakeData;
    private ClientsBox clientsBox;
    private CancelableScheduler scheduler;
    private Configuration configuration;

    @BeforeEach
    void setUp() {
        ackManager = mock(AckManager.class);
        disconnectableHub = mock(DisconnectableHub.class);
        storeFactory = mock(StoreFactory.class);
        handshakeData = mock(HandshakeData.class);
        clientsBox = mock(ClientsBox.class);
        scheduler = mock(CancelableScheduler.class);
        configuration = new Configuration();

        when(handshakeData.getHttpHeaders()).thenReturn(new io.netty.handler.codec.http.DefaultHttpHeaders());

        clientHead = new ClientHead(
                UUID.randomUUID(),
                ackManager,
                disconnectableHub,
                storeFactory,
                handshakeData,
                clientsBox,
                Transport.WEBSOCKET,
                scheduler,
                configuration,
                new HashMap<>());
    }

    @Test
    void testPendingBinaryPacketReleasedOnClear() {
        Packet packet = new Packet(PacketType.MESSAGE);
        packet.setSubType(PacketType.BINARY_EVENT);
        ByteBuf buf = Unpooled.copiedBuffer("451-[\"upload\",{\"_placeholder\":true,\"num\":0}]", CharsetUtil.UTF_8);
        assertEquals(1, buf.refCnt());

        clientHead.setPendingBinaryPacket(packet, buf);
        assertEquals(packet, clientHead.getLastBinaryPacket());
        assertEquals(buf, clientHead.getLastBinaryPacketSource());

        clientHead.clearPendingBinaryPacket();

        assertNull(clientHead.getLastBinaryPacket());
        assertNull(clientHead.getLastBinaryPacketSource());
        assertEquals(0, buf.refCnt());
    }

    @Test
    void testPendingBinaryPacketReleasedOnChannelDisconnect() {
        Packet packet = new Packet(PacketType.MESSAGE);
        packet.setSubType(PacketType.BINARY_EVENT);
        ByteBuf buf = Unpooled.copiedBuffer("451-[\"upload\",{\"_placeholder\":true,\"num\":0}]", CharsetUtil.UTF_8);
        assertEquals(1, buf.refCnt());

        clientHead.setPendingBinaryPacket(packet, buf);
        assertEquals(packet, clientHead.getLastBinaryPacket());

        clientHead.onChannelDisconnect();

        assertNull(clientHead.getLastBinaryPacket());
        assertNull(clientHead.getLastBinaryPacketSource());
        assertEquals(0, buf.refCnt());
    }

    @Test
    void testSetPendingBinaryPacketReplacesAndReleasesPreviousSource() {
        Packet packet1 = new Packet(PacketType.MESSAGE);
        packet1.setSubType(PacketType.BINARY_EVENT);
        ByteBuf buf1 = Unpooled.copiedBuffer("packet1_source", CharsetUtil.UTF_8);

        Packet packet2 = new Packet(PacketType.MESSAGE);
        packet2.setSubType(PacketType.BINARY_EVENT);
        ByteBuf buf2 = Unpooled.copiedBuffer("packet2_source", CharsetUtil.UTF_8);

        clientHead.setPendingBinaryPacket(packet1, buf1);
        assertEquals(1, buf1.refCnt());

        // Setting packet2 should release buf1
        clientHead.setPendingBinaryPacket(packet2, buf2);

        assertEquals(0, buf1.refCnt());
        assertEquals(1, buf2.refCnt());
        assertEquals(packet2, clientHead.getLastBinaryPacket());
        assertEquals(buf2, clientHead.getLastBinaryPacketSource());

        clientHead.clearPendingBinaryPacket();
        assertEquals(0, buf2.refCnt());
    }

    @Test
    void testUpgradeDiscardsObsoletePollingNoop() {
        EmbeddedChannel websocketChannel = new EmbeddedChannel();
        clientHead.bindChannel(websocketChannel, Transport.WEBSOCKET);

        Packet noop = new Packet(PacketType.NOOP);
        Packet message = new Packet(PacketType.MESSAGE);
        clientHead.getPacketsQueue(Transport.POLLING).add(noop);
        clientHead.getPacketsQueue(Transport.POLLING).add(message);
        clientHead.beginUpgrade();

        clientHead.upgradeCurrentTransport(Transport.WEBSOCKET);

        assertFalse(clientHead.isUpgradeInProgress());
        assertEquals(1, clientHead.getPacketsQueue(Transport.WEBSOCKET).size());
        assertTrue(clientHead.getPacketsQueue(Transport.WEBSOCKET).contains(message));
        assertFalse(clientHead.getPacketsQueue(Transport.WEBSOCKET).contains(noop));
        websocketChannel.finishAndReleaseAll();
    }

    /** Verifies should schedule independent timeouts for poll flush listeners. */
    @Test
    void shouldScheduleIndependentTimeoutsForPollFlushListeners() {
        Runnable firstListener = mock(Runnable.class);
        Runnable secondListener = mock(Runnable.class);

        clientHead.onPollFlushed(firstListener, 5000);
        clientHead.onPollFlushed(secondListener, 5000);

        ArgumentCaptor<SchedulerKey> keyCaptor = ArgumentCaptor.forClass(SchedulerKey.class);
        ArgumentCaptor<Runnable> timeoutCaptor = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler, times(2)).schedule(keyCaptor.capture(), timeoutCaptor.capture(), eq(5000L),
                eq(TimeUnit.MILLISECONDS));
        assertNotEquals(keyCaptor.getAllValues().get(0), keyCaptor.getAllValues().get(1));

        timeoutCaptor.getAllValues().get(0).run();
        timeoutCaptor.getAllValues().get(1).run();

        verify(firstListener).run();
        verify(secondListener).run();
    }

    @Test
    void shouldCancelEachPollFlushTimeoutWhenPollingFlushes() {
        Runnable firstListener = mock(Runnable.class);
        Runnable secondListener = mock(Runnable.class);

        clientHead.onPollFlushed(firstListener, 5000);
        clientHead.onPollFlushed(secondListener, 5000);

        ArgumentCaptor<SchedulerKey> keyCaptor = ArgumentCaptor.forClass(SchedulerKey.class);
        verify(scheduler, times(2)).schedule(keyCaptor.capture(), org.mockito.ArgumentMatchers.any(Runnable.class),
                eq(5000L), eq(TimeUnit.MILLISECONDS));

        clientHead.notifyPollFlushed();

        verify(scheduler).cancel(keyCaptor.getAllValues().get(0));
        verify(scheduler).cancel(keyCaptor.getAllValues().get(1));
        verify(firstListener).run();
        verify(secondListener).run();
    }

    @Test
    void testLastNamespaceDisconnectKeepsEngineIoSessionUntilTransportCloses() {
        Namespace namespace = mock(Namespace.class);
        NamespaceClient namespaceClient = mock(NamespaceClient.class);
        when(namespaceClient.getNamespace()).thenReturn(namespace);

        clientHead.addNamespaceClient(namespaceClient);
        clientHead.removeNamespaceClient(namespaceClient);

        assertTrue(clientHead.getNamespaces().isEmpty());
        verify(disconnectableHub, never()).onDisconnect(clientHead);

        clientHead.onChannelDisconnect();

        verify(disconnectableHub).onDisconnect(clientHead);
    }

    @Test
    void shouldAtomicallyDetachTransportAndRejectLatePollingBindOnDisconnect() {
        EmbeddedChannel boundChannel = new EmbeddedChannel();
        EmbeddedChannel lateChannel = new EmbeddedChannel();
        assertTrue(clientHead.tryBindPollingChannel(boundChannel));

        clientHead.onChannelDisconnect();

        assertFalse(clientHead.tryBindPollingChannel(lateChannel));
        verify(clientsBox).remove(boundChannel);
        verify(clientsBox, never()).add(lateChannel, clientHead);
        boundChannel.finishAndReleaseAll();
        lateChannel.finishAndReleaseAll();
    }

    @Test
    void shouldNotBlockCompetingEventLoopWhileInvokingNamespaceDisconnectListener() throws Exception {
        Namespace namespace = mock(Namespace.class);
        NamespaceClient namespaceClient = mock(NamespaceClient.class);
        when(namespaceClient.getNamespace()).thenReturn(namespace);
        clientHead.addNamespaceClient(namespaceClient);

        EmbeddedChannel lateChannel = new EmbeddedChannel();
        CountDownLatch bindReturned = new CountDownLatch(1);
        AtomicBoolean bindRejected = new AtomicBoolean();
        doAnswer(invocation -> {
            Thread competingEventLoop = new Thread(() -> {
                bindRejected.set(!clientHead.tryBindPollingChannel(lateChannel));
                bindReturned.countDown();
            });
            competingEventLoop.start();

            assertTrue(bindReturned.await(1, TimeUnit.SECONDS),
                    "a second EventLoop must not block behind namespace listener execution");
            competingEventLoop.join();
            return null;
        }).when(namespaceClient).onDisconnect();

        clientHead.onChannelDisconnect();

        assertTrue(bindRejected.get());
        lateChannel.finishAndReleaseAll();
    }

    /** Verifies test disconnect during enqueue preserves other packets. */
    @Test
    void testDisconnectDuringEnqueuePreservesOtherPackets() {
        ClientHead sendingClient = spy(clientHead);
        Queue<Packet> queue = sendingClient.getPacketsQueue(Transport.WEBSOCKET);
        Packet pending = new Packet(PacketType.PING);
        Packet disconnect = new Packet(PacketType.MESSAGE);
        disconnect.setSubType(PacketType.DISCONNECT);
        queue.add(pending);
        doReturn(true).doAnswer(invocation -> {
            // A concurrent disconnect enqueues its packet before the second check.
            queue.add(disconnect);
            return false;
        }).when(sendingClient).isConnected();

        assertNull(sendingClient.send(new Packet(PacketType.MESSAGE), Transport.WEBSOCKET));
        assertEquals(2, queue.size());
        assertEquals(pending, queue.poll());
        assertEquals(disconnect, queue.poll());
    }

    /** Verifies test send checks channel writability. */
    @Test
    void testSendChecksChannelWritability() {
        Channel channel = mock(Channel.class);
        Attribute<Boolean> writeOnceAttr = mock(Attribute.class);
        when(channel.attr(EncoderHandler.WRITE_ONCE)).thenReturn(writeOnceAttr);
        when(channel.isActive()).thenReturn(true);
        when(channel.isWritable()).thenReturn(false);

        clientHead.bindChannel(channel, Transport.WEBSOCKET);
        assertFalse(clientHead.isWritable(Transport.WEBSOCKET));

        Packet packet = new Packet(PacketType.MESSAGE);
        ChannelFuture future = clientHead.send(packet, Transport.WEBSOCKET);

        assertNull(future, "send() must return null when channel is not writable");
        assertEquals(1, clientHead.getPacketsQueue(Transport.WEBSOCKET).size(),
                "Packet should be queued when channel is not writable");

        // When channel becomes writable, flush() writes pending packets
        when(channel.isWritable()).thenReturn(true);
        assertTrue(clientHead.isWritable(Transport.WEBSOCKET));
        when(channel.writeAndFlush(any())).thenReturn(mock(ChannelFuture.class));

        ChannelFuture flushFuture = clientHead.flush(Transport.WEBSOCKET);
        assertNotNull(flushFuture);
        verify(channel).writeAndFlush(any(OutPacketMessage.class));
    }

    @Test
    void testBackpressureMaxPendingPacketsDisconnectsSlowConsumer() {
        configuration.setMaxPendingPackets(3);

        Channel channel = mock(Channel.class);
        Attribute<Boolean> writeOnceAttr = mock(Attribute.class);
        when(channel.attr(EncoderHandler.WRITE_ONCE)).thenReturn(writeOnceAttr);
        when(channel.isActive()).thenReturn(true);
        when(channel.isOpen()).thenReturn(true);
        when(channel.isWritable()).thenReturn(false);

        clientHead.bindChannel(channel, Transport.WEBSOCKET);
        assertTrue(clientHead.isConnected());

        clientHead.send(new Packet(PacketType.MESSAGE), Transport.WEBSOCKET);
        assertEquals(1, clientHead.getPacketsQueue(Transport.WEBSOCKET).size());
        assertTrue(clientHead.isConnected());

        clientHead.send(new Packet(PacketType.MESSAGE), Transport.WEBSOCKET);
        assertEquals(2, clientHead.getPacketsQueue(Transport.WEBSOCKET).size());
        assertTrue(clientHead.isConnected());

        clientHead.send(new Packet(PacketType.MESSAGE), Transport.WEBSOCKET);
        assertEquals(3, clientHead.getPacketsQueue(Transport.WEBSOCKET).size());
        assertTrue(clientHead.isConnected());

        // 4th packet exceeds maxPendingPackets(3) -> disconnects slow consumer, clears queue, and closes zombie channel
        clientHead.send(new Packet(PacketType.MESSAGE), Transport.WEBSOCKET);
        assertFalse(clientHead.isConnected(), "Client must be disconnected when pending queue exceeds limit");
        assertEquals(0, clientHead.getPacketsQueue(Transport.WEBSOCKET).size(),
                "Pending queue must be cleared when slow consumer is disconnected");
        verify(channel).close();
    }

    @Test
    void shouldCountOnlySuccessfulRemoveIfRemovals() {
        java.util.Queue<Packet> queue = new TransportState().getPacketsQueue();
        Packet packet = new Packet(PacketType.NOOP);
        queue.add(packet);
        assertFalse(queue.removeIf(candidate -> {
            assertEquals(packet, queue.poll());
            return true;
        }));
        queue.add(new Packet(PacketType.PING));
        assertEquals(1, queue.size());
        assertFalse(queue.removeIf(candidate -> false));
        assertEquals(1, queue.size());
    }

    @Test
    void shouldTrackProbePongSeparatelyFromUpgrade() {
        clientHead.beginUpgrade();
        assertTrue(clientHead.isUpgradeInProgress());
        assertFalse(clientHead.isProbePongComplete());
        clientHead.completeProbePong();
        assertTrue(clientHead.isProbePongComplete());
        clientHead.failUpgrade();
        assertFalse(clientHead.isUpgradeInProgress());
        assertFalse(clientHead.isProbePongComplete());
    }

    @Test
    void shouldPreserveSharedQueueUntilDeferredCloseCompletes() {
        Channel channel = mock(Channel.class);
        EmbeddedChannel promiseChannel = new EmbeddedChannel();
        io.netty.channel.DefaultChannelPromise closeWrite =
                new io.netty.channel.DefaultChannelPromise(promiseChannel);
        when(channel.isWritable()).thenReturn(true);
        when(channel.isActive()).thenReturn(true);
        when(channel.writeAndFlush(any(OutPacketMessage.class))).thenReturn(closeWrite);
        clientHead.bindChannel(channel, Transport.WEBSOCKET);
        clientHead.upgradeCurrentTransport(Transport.WEBSOCKET);

        clientHead.disconnectWithProtocolClose();

        assertEquals(PacketType.CLOSE, clientHead.getPacketsQueue(Transport.WEBSOCKET).peek().getType());
        closeWrite.setSuccess();
        promiseChannel.runPendingTasks();
        assertTrue(clientHead.getPacketsQueue(Transport.WEBSOCKET).isEmpty());
        promiseChannel.finishAndReleaseAll();
    }

    /** Verifies test transport state counting queue operations maintain exact size. */
    @Test
    void testTransportStateCountingQueueOperationsMaintainExactSize() {
        TransportState state = new TransportState();
        Packet p1 = new Packet(PacketType.PING);
        Packet p2 = new Packet(PacketType.PONG);
        Packet p3 = new Packet(PacketType.NOOP);

        assertEquals(0, state.getPacketsQueue().size());
        state.getPacketsQueue().add(p1);
        assertTrue(state.getPacketsQueue().offer(p2));
        state.getPacketsQueue().add(p3);
        assertEquals(3, state.getPacketsQueue().size());

        assertTrue(state.getPacketsQueue().removeIf(p -> p.getType() == PacketType.NOOP));
        assertEquals(2, state.getPacketsQueue().size());

        assertEquals(p1, state.getPacketsQueue().poll());
        assertEquals(1, state.getPacketsQueue().size());

        assertTrue(state.getPacketsQueue().remove(p2));
        assertEquals(0, state.getPacketsQueue().size());

        state.getPacketsQueue().add(p1);
        state.getPacketsQueue().clear();
        state.clearPacketsQueue();
        assertEquals(0, state.getPacketsQueue().size());
    }

    @Test
    void testPartialPendingBinaryAttachmentsReleasedOnDisconnectAndReplace() {
        Packet packet1 = new Packet(PacketType.MESSAGE);
        packet1.setSubType(PacketType.BINARY_EVENT);
        packet1.initAttachments(3);
        ByteBuf att0 = Unpooled.copiedBuffer("att0", CharsetUtil.UTF_8);
        ByteBuf att1 = Unpooled.copiedBuffer("att1", CharsetUtil.UTF_8);
        packet1.addAttachment(att0);
        packet1.addAttachment(att1);
        ByteBuf source1 = Unpooled.copiedBuffer("source1", CharsetUtil.UTF_8);

        clientHead.setPendingBinaryPacket(packet1, source1);

        Packet packet2 = new Packet(PacketType.MESSAGE);
        packet2.setSubType(PacketType.BINARY_EVENT);
        packet2.initAttachments(2);
        ByteBuf att2 = Unpooled.copiedBuffer("att2", CharsetUtil.UTF_8);
        packet2.addAttachment(att2);
        ByteBuf source2 = Unpooled.copiedBuffer("source2", CharsetUtil.UTF_8);

        // Replacing packet1 must release source1 AND packet1's partial attachments
        clientHead.setPendingBinaryPacket(packet2, source2);
        assertEquals(0, source1.refCnt());
        assertEquals(0, att0.refCnt());
        assertEquals(0, att1.refCnt());
        assertEquals(1, source2.refCnt());
        assertEquals(1, att2.refCnt());

        // Disconnecting must release source2 AND packet2's partial attachment
        clientHead.onChannelDisconnect();
        assertEquals(0, source2.refCnt());
        assertEquals(0, att2.refCnt());
        assertNull(clientHead.getLastBinaryPacket());
    }

    @Test
    void testPendingBinaryPacketTimeoutDiscardsIncompleteAttachments() {
        configuration.setBinaryPacketTimeout(2500);
        Packet packet = new Packet(PacketType.MESSAGE);
        packet.setSubType(PacketType.BINARY_EVENT);
        packet.initAttachments(2);
        ByteBuf partialAttachment = Unpooled.copiedBuffer("partial", CharsetUtil.UTF_8);
        packet.addAttachment(partialAttachment);
        ByteBuf source = Unpooled.copiedBuffer("source", CharsetUtil.UTF_8);

        clientHead.setPendingBinaryPacket(packet, source);

        SchedulerKey expectedKey = new SchedulerKey(SchedulerKey.Type.BINARY_PACKET_TIMEOUT, clientHead.getSessionId());
        ArgumentCaptor<Runnable> timeoutCaptor = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(eq(expectedKey), timeoutCaptor.capture(), eq(2500L), eq(TimeUnit.MILLISECONDS));

        timeoutCaptor.getValue().run();

        assertNull(clientHead.getLastBinaryPacket());
        assertNull(clientHead.getLastBinaryPacketSource());
        assertEquals(0, source.refCnt());
        assertEquals(0, partialAttachment.refCnt());
    }

    @Test
    void testCumulativeBinaryPacketPayloadLimitRejectsAndReleasesMemory() throws Exception {
        configuration.setMaxBinaryPacketPayloadLength(160);
        JacksonJsonSupport jsonSupport = new JacksonJsonSupport();
        jsonSupport.addEventMapping("", "upload", byte[].class, byte[].class, byte[].class);
        PacketDecoder decoder = new PacketDecoder(jsonSupport, ackManager);

        ByteBuf header = Unpooled.copiedBuffer(
                "453-[\"upload\",{\"_placeholder\":true,\"num\":0},"
                        + "{\"_placeholder\":true,\"num\":1},"
                        + "{\"_placeholder\":true,\"num\":2}]",
                CharsetUtil.UTF_8);
        try {
            Packet pending = decoder.decodePackets(header, clientHead, Transport.WEBSOCKET);
            assertNotNull(pending);
            assertFalse(pending.isAttachmentsLoaded());
        } finally {
            header.release();
        }

        // First 24-byte raw frame -> 32-byte Base64 (~142 cumulative bytes <= 160) succeeds
        ByteBuf frame1 = Unpooled.copiedBuffer(new byte[24]);
        try {
            Packet interim = decoder.decodePackets(frame1, clientHead, Transport.WEBSOCKET);
            assertNotNull(interim);
            assertNotNull(clientHead.getLastBinaryPacket());
        } finally {
            frame1.release();
        }

        // Second 48-byte raw frame -> 64-byte Base64 (> 160 cumulative bytes) is rejected & cleaned up
        ByteBuf frame2 = Unpooled.copiedBuffer(new byte[48]);
        try {
            IOException ex = assertThrows(IOException.class,
                    () -> decoder.decodePackets(frame2, clientHead, Transport.WEBSOCKET));
            assertTrue(ex.getMessage().contains("exceeds maximum allowed limit"));
        } finally {
            frame2.release();
        }

        assertNull(clientHead.getLastBinaryPacket());
        assertNull(clientHead.getLastBinaryPacketSource());
    }
}
