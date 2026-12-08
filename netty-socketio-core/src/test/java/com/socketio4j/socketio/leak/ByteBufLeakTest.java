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
package com.socketio4j.socketio.leak;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import com.socketio4j.socketio.Configuration;
import com.socketio4j.socketio.DisconnectableHub;
import com.socketio4j.socketio.HandshakeData;
import com.socketio4j.socketio.Transport;
import com.socketio4j.socketio.ack.AckManager;
import com.socketio4j.socketio.handler.ClientHead;
import com.socketio4j.socketio.handler.ClientsBox;
import com.socketio4j.socketio.protocol.EngineIOVersion;
import com.socketio4j.socketio.protocol.JacksonJsonSupport;
import com.socketio4j.socketio.protocol.JsonSupport;
import com.socketio4j.socketio.protocol.Packet;
import com.socketio4j.socketio.protocol.PacketDecoder;
import com.socketio4j.socketio.protocol.PacketEncoder;
import com.socketio4j.socketio.protocol.PacketType;
import com.socketio4j.socketio.scheduler.CancelableScheduler;
import com.socketio4j.socketio.store.StoreFactory;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.util.CharsetUtil;
import io.netty.util.ResourceLeakDetector;
import io.netty.util.ResourceLeakDetectorFactory;
import io.netty.util.ResourceLeakTracker;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PARANOID level resource leak test suite.
 * Enforces Netty ResourceLeakDetector.Level.PARANOID and explicit LeakListener assertions across all test methods.
 */

public class ByteBufLeakTest {

    private static final AtomicBoolean leakDetected = new AtomicBoolean(false);
    private static final AtomicReference<String> leakDetails = new AtomicReference<>("");
    private static final AtomicBoolean ignoreGlobalLeak = new AtomicBoolean(false);
    private static ResourceLeakDetector.Level previousLeakDetectorLevel;
    private static ResourceLeakDetectorFactory previousLeakDetectorFactory;

    private PacketEncoder encoder;
    private PacketDecoder decoder;
    private JsonSupport jsonSupport;
    private Configuration configuration;
    private final java.util.List<ByteBuf> ownedAllocations = new java.util.ArrayList<>();
    private ByteBufAllocator allocator;

    /** Executes tracking allocator. */
    private ByteBufAllocator trackingAllocator(boolean direct) {
        return new io.netty.buffer.AbstractByteBufAllocator(direct) {
            /** Executes new heap buffer. */
            @Override
            protected ByteBuf newHeapBuffer(int initial, int maximum) {
                ByteBuf buffer = io.netty.buffer.UnpooledByteBufAllocator.DEFAULT.heapBuffer(initial, maximum);
                ownedAllocations.add(buffer);
                return buffer;
            }

            /** Executes new direct buffer. */
            @Override
            protected ByteBuf newDirectBuffer(int initial, int maximum) {
                ByteBuf buffer = io.netty.buffer.UnpooledByteBufAllocator.DEFAULT.directBuffer(initial, maximum);
                ownedAllocations.add(buffer);
                return buffer;
            }

            /** Executes is direct buffer pooled. */
            @Override
            public boolean isDirectBufferPooled() {
                return false;
            }
        };
    }
    private AutoCloseable closeableMocks;

    @Mock
    private AckManager ackManager;

    @Mock
    private ClientHead clientHead;

    @BeforeAll
    public static void enableParanoidLeakDetector() {
        previousLeakDetectorLevel = ResourceLeakDetector.getLevel();
        previousLeakDetectorFactory = ResourceLeakDetectorFactory.instance();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        ResourceLeakDetectorFactory.setResourceLeakDetectorFactory(
                new ResourceLeakDetectorFactory() {
                    @Override
                    public <T> ResourceLeakDetector<T> newResourceLeakDetector(Class<T> resource, int samplingInterval, long maxActive) {
                        ResourceLeakDetector<T> detector = new ResourceLeakDetector<>(resource, samplingInterval, maxActive);
                        detector.setLeakListener((resourceType, records) -> {
                            if (!ignoreGlobalLeak.get()) {
                                leakDetected.set(true);
                                leakDetails.set("Resource leak detected in " + resourceType + ": " + records);
                            }
                        });
                        return detector;
                    }
                });
    }

    @AfterAll
    public static void restoreLeakDetectorLevel() {
        ResourceLeakDetector.setLevel(previousLeakDetectorLevel);
        if (previousLeakDetectorFactory != null) {
            ResourceLeakDetectorFactory.setResourceLeakDetectorFactory(previousLeakDetectorFactory);
        }
        ignoreGlobalLeak.set(false);
        leakDetected.set(false);
        leakDetails.set("");
    }

    /** Initializes test fixtures before each test. */
    @BeforeEach
    public void setUp() {
        leakDetected.set(false);
        leakDetails.set("");

        closeableMocks = MockitoAnnotations.openMocks(this);

        configuration = new Configuration();
        configuration.setPreferDirectBuffer(false);

        jsonSupport = new JacksonJsonSupport();
        allocator = trackingAllocator(false);

        encoder = new PacketEncoder(configuration, jsonSupport);
        decoder = new PacketDecoder(jsonSupport, ackManager);

        when(clientHead.getEngineIOVersion()).thenReturn(EngineIOVersion.V4);
        when(clientHead.getSessionId()).thenReturn(UUID.randomUUID());
    }

    /** Cleans up resources after test execution. */
    @AfterEach
    public void tearDown() throws Exception {
        if (closeableMocks != null) {
            closeableMocks.close();
        }
        for (ByteBuf allocation : ownedAllocations) {
            assertEquals(0, allocation.refCnt(), "Every codec-owned allocation must be released");
        }
        assertFalse(leakDetected.get(), leakDetails::get);
    }

    /** Verifies test encoder decoder cycles zero leaks. */
    @Test
    public void testEncoderDecoderCyclesZeroLeaks() throws IOException {
        for (int i = 0; i < 2000; i++) {
            // 1. Encode packet
            Packet packet = new Packet(PacketType.MESSAGE);
            packet.setSubType(PacketType.EVENT);
            packet.setNsp("/leakTest");
            packet.setName("pingEvent");
            packet.setData(Arrays.asList("data_" + i));

            ByteBuf encodedBuffer = Unpooled.buffer();
            encoder.encodePacket(EngineIOVersion.V4, packet, encodedBuffer, allocator, false);
            assertFalse(ownedAllocations.isEmpty(), "Encoder must allocate through the tracking allocator");

            assertNotNull(encodedBuffer);

            // 2. Decode packet
            Packet decodedPacket = decoder.decodePackets(encodedBuffer, clientHead, Transport.POLLING);
            assertNotNull(decodedPacket);

            assertTrue(encodedBuffer.release(), "Test-owned buffer must have exactly one reference");
            assertEquals(0, encodedBuffer.refCnt());
        }
    }

    /** Verifies test batch polling cycles zero leaks. */
    @Test
    public void testBatchPollingCyclesZeroLeaks() throws IOException {
        for (int i = 0; i < 1000; i++) {
            Queue<Packet> queue = new LinkedList<>();

            Packet p1 = new Packet(PacketType.MESSAGE);
            p1.setSubType(PacketType.CONNECT);
            p1.setNsp("");
            queue.add(p1);

            Packet p2 = new Packet(PacketType.MESSAGE);
            p2.setSubType(PacketType.EVENT);
            p2.setNsp("");
            p2.setName("batchEvent");
            p2.setData(Arrays.asList("val_" + i));
            queue.add(p2);

            ByteBuf batchBuf = Unpooled.buffer();
            encoder.encodePackets(EngineIOVersion.V4, queue, batchBuf, allocator, 10);
            assertFalse(ownedAllocations.isEmpty(), "Encoder must allocate through the tracking allocator");

            assertNotNull(batchBuf);

            Packet decodedFirst = decoder.decodePackets(batchBuf, clientHead, Transport.POLLING);
            assertNotNull(decodedFirst);

            assertTrue(batchBuf.release(), "Test-owned buffer must have exactly one reference");
            assertEquals(0, batchBuf.refCnt());
        }
    }

    /** Verifies test direct buffer encoder decoder cycles zero leaks. */
    @Test
    public void testDirectBufferEncoderDecoderCyclesZeroLeaks() throws IOException {
        Configuration directConfig = new Configuration();
        directConfig.setPreferDirectBuffer(true);
        PacketEncoder directEncoder = new PacketEncoder(directConfig, jsonSupport);
        ByteBufAllocator directAllocator = trackingAllocator(true);

        for (int i = 0; i < 1000; i++) {
            Packet packet = new Packet(PacketType.MESSAGE);
            packet.setSubType(PacketType.EVENT);
            packet.setNsp("/directBuffer");
            packet.setName("directEvent");
            packet.setData(Arrays.asList("direct_data_" + i));

            ByteBuf directBuffer = Unpooled.directBuffer();
            directEncoder.encodePacket(EngineIOVersion.V4, packet, directBuffer, directAllocator, false);
            assertFalse(ownedAllocations.isEmpty(), "Encoder must allocate through the tracking allocator");
            assertNotNull(directBuffer);

            Packet decodedPacket = decoder.decodePackets(directBuffer, clientHead, Transport.POLLING);
            assertNotNull(decodedPacket);

            assertTrue(directBuffer.release(), "Test-owned buffer must have exactly one reference");
            assertEquals(0, directBuffer.refCnt());
        }
    }

    /** Verifies test actual netty leak detection. */
    @Test
    public void testActualNettyLeakDetection() throws InterruptedException {
        ignoreGlobalLeak.set(true);
        try {
            AtomicBoolean leakFired = new AtomicBoolean(false);
            ResourceLeakDetector<ByteBuf> testDetector = new ResourceLeakDetector<>(ByteBuf.class, 1);
            testDetector.setLeakListener((resourceType, records) -> leakFired.set(true));

            // 1. Allocate a buffer and track it with Netty's detector without releasing
            ByteBuf unreleased = io.netty.buffer.UnpooledByteBufAllocator.DEFAULT.heapBuffer(64);
            ResourceLeakTracker<ByteBuf> tracker = testDetector.track(unreleased);
            assertNotNull(tracker, "Tracker must be active under sampling rate 1");

            // 2. Drop the buffer reference without calling release()
            unreleased = null;

            // 3. Force GC and poll Netty leak detector reference queue
            for (int i = 0; i < 20; i++) {
                System.gc();
                System.runFinalization();
                Thread.sleep(50);

                // Netty processes reference queues on subsequent track() calls
                ByteBuf dummy = io.netty.buffer.UnpooledByteBufAllocator.DEFAULT.heapBuffer(16);
                ResourceLeakTracker<ByteBuf> dummyTracker = testDetector.track(dummy);
                dummy.release();
                if (dummyTracker != null) {
                    dummyTracker.close(dummy);
                }

                if (leakFired.get()) {
                    break;
                }
            }

            // 4. Assert that Netty's actual GC leak detector fired!
            assertTrue(leakFired.get(), "Netty's actual GC leak detector must detect unreleased ByteBuf");
        } finally {
            leakDetected.set(false);
            leakDetails.set("");
            ignoreGlobalLeak.set(false);
        }
    }

    @Test
    public void testMultiAttachmentBinaryEventCyclesZeroLeaks() throws Exception {
        jsonSupport.addEventMapping("", "binLeakEvent",
                byte[].class, byte[].class, byte[].class,
                byte[].class, byte[].class, byte[].class);

        ClientHead realClient = createRealClientHead();
        String headerPayload = "456-[\"binLeakEvent\","
                + "{\"_placeholder\":true,\"num\":0},"
                + "{\"_placeholder\":true,\"num\":1},"
                + "{\"num\":2,\"_placeholder\":true},"
                + "{\"_placeholder\":true,\"num\":3},"
                + "{\"_placeholder\":true,\"num\":4},"
                + "{\"num\":5,\"_placeholder\":true}]";

        for (int cycle = 0; cycle < 150; cycle++) {
            ByteBuf headerBuf = Unpooled.copiedBuffer(headerPayload, CharsetUtil.UTF_8);
            try {
                Packet headerPkt = decoder.decodePackets(headerBuf, realClient, Transport.WEBSOCKET);
                assertNotNull(headerPkt);
                assertFalse(headerPkt.isAttachmentsLoaded());
            } finally {
                headerBuf.release();
            }

            Packet completed = null;
            for (int idx = 0; idx < 6; idx++) {
                byte[] expected = new byte[]{(byte) cycle, (byte) idx, 10, 20, 30, 40, 50};
                ByteBuf frameBuf = Unpooled.copiedBuffer(expected);
                try {
                    completed = decoder.decodePackets(frameBuf, realClient, Transport.WEBSOCKET);
                } finally {
                    frameBuf.release();
                }
            }
            assertNotNull(completed);
            assertTrue(completed.isAttachmentsLoaded());
            assertNull(realClient.getLastBinaryPacket());
            assertNull(realClient.getLastBinaryPacketSource());

            @SuppressWarnings("unchecked")
            List<Object> args = (List<Object>) completed.getData();
            assertEquals(6, args.size());
            for (int idx = 0; idx < 6; idx++) {
                assertArrayEquals(
                        new byte[]{(byte) cycle, (byte) idx, 10, 20, 30, 40, 50},
                        (byte[]) args.get(idx));
            }
        }

        forceGcAndDrainLeakQueue();
        assertFalse(leakDetected.get(), leakDetails::get);
    }

    @Test
    public void testAbortedPartialBinaryUploadAndMalformedPlaceholderZeroLeaks() throws Exception {
        jsonSupport.addEventMapping("", "partialBin", byte[].class, byte[].class, byte[].class);

        for (int cycle = 0; cycle < 100; cycle++) {
            ClientHead partialClient = createRealClientHead();
            ByteBuf headerBuf = Unpooled.copiedBuffer(
                    "453-[\"partialBin\",{\"_placeholder\":true,\"num\":0},"
                            + "{\"_placeholder\":true,\"num\":1},"
                            + "{\"_placeholder\":true,\"num\":2}]",
                    CharsetUtil.UTF_8);
            try {
                decoder.decodePackets(headerBuf, partialClient, Transport.WEBSOCKET);
            } finally {
                headerBuf.release();
            }

            for (int idx = 0; idx < 2; idx++) {
                ByteBuf frameBuf = Unpooled.copiedBuffer(new byte[]{(byte) cycle, (byte) idx, 1, 2, 3});
                try {
                    decoder.decodePackets(frameBuf, partialClient, Transport.WEBSOCKET);
                } finally {
                    frameBuf.release();
                }
            }
            // Abruptly disconnect before 3rd frame arrives
            partialClient.onChannelDisconnect();
            assertNull(partialClient.getLastBinaryPacket());

            // Also exercise malformed placeholder exception path
            ClientHead malformedClient = createRealClientHead();
            ByteBuf badHeader = Unpooled.copiedBuffer(
                    "452-[\"partialBin\",{\"_placeholder\":true,\"num\":0},{\"missing_num\":true}]",
                    CharsetUtil.UTF_8);
            try {
                decoder.decodePackets(badHeader, malformedClient, Transport.WEBSOCKET);
            } finally {
                badHeader.release();
            }

            ByteBuf firstFrame = Unpooled.copiedBuffer(new byte[]{7, 8, 9});
            try {
                decoder.decodePackets(firstFrame, malformedClient, Transport.WEBSOCKET);
            } finally {
                firstFrame.release();
            }

            ByteBuf secondFrame = Unpooled.copiedBuffer(new byte[]{10, 11, 12});
            try {
                assertThrows(IllegalStateException.class,
                        () -> decoder.decodePackets(secondFrame, malformedClient, Transport.WEBSOCKET));
            } finally {
                secondFrame.release();
            }
            assertNull(malformedClient.getLastBinaryPacket());
            assertNull(malformedClient.getLastBinaryPacketSource());
        }

        forceGcAndDrainLeakQueue();
        assertFalse(leakDetected.get(), leakDetails::get);
    }

    private ClientHead createRealClientHead() {
        return new ClientHead(
                UUID.randomUUID(),
                ackManager,
                mock(DisconnectableHub.class),
                mock(StoreFactory.class),
                mock(HandshakeData.class),
                new ClientsBox(),
                Transport.WEBSOCKET,
                mock(CancelableScheduler.class),
                configuration,
                Collections.emptyMap());
    }

    private static void forceGcAndDrainLeakQueue() throws InterruptedException {
        for (int i = 0; i < 10; i++) {
            System.gc();
            System.runFinalization();
            Thread.sleep(20);
            for (int j = 0; j < 8; j++) {
                ByteBuf probe = io.netty.buffer.UnpooledByteBufAllocator.DEFAULT.heapBuffer(32);
                probe.release();
            }
            if (leakDetected.get()) {
                break;
            }
        }
    }
}
