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
package com.socketio4j.socketio;

import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.socketio4j.socketio.nativeio.TransportType;

import io.netty.util.ResourceLeakDetector;
import io.netty.util.concurrent.Future;
import io.socket.client.IO;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SocketIOServerTest {

    @Test
    void testConfigurationLeakDetectionLevel() {
        Configuration config = new Configuration();
        assertNull(config.getLeakDetectionLevel());

        config.setLeakDetectionLevel(ResourceLeakDetector.Level.ADVANCED);
        assertEquals(ResourceLeakDetector.Level.ADVANCED, config.getLeakDetectionLevel());

        Configuration copy = new Configuration(config);
        assertEquals(ResourceLeakDetector.Level.ADVANCED, copy.getLeakDetectionLevel());
    }

    @Test
    void testSocketIOServerAppliesLeakDetectionLevel() {
        ResourceLeakDetector.Level prev = ResourceLeakDetector.getLevel();
        try {
            Configuration configuration = new Configuration();
            configuration.setHostname("127.0.0.1");
            configuration.setPort(0);
            configuration.setTransportType(TransportType.NIO);
            configuration.setLeakDetectionLevel(ResourceLeakDetector.Level.ADVANCED);

            SocketIOServer server = new SocketIOServer(configuration);
            try {
                server.start();
                assertEquals(ResourceLeakDetector.Level.ADVANCED, ResourceLeakDetector.getLevel());
            } finally {
                server.stop();
            }
        } finally {
            ResourceLeakDetector.setLevel(prev);
        }
    }

    @Test
    void startPublishesEphemeralPortBeforeReturning() {
        Configuration configuration = new Configuration();
        configuration.setHostname("127.0.0.1");
        configuration.setPort(0);
        configuration.setTransportType(TransportType.NIO);

        SocketIOServer server = new SocketIOServer(configuration);
        try {
            server.start();

            assertTrue(server.isStarted());
            assertTrue(configuration.getPort() > 0,
                    "start() must publish the OS-assigned ephemeral port before it returns");
        } finally {
            server.stop();
        }
    }

    @Test
    void startAsyncReturnsSucceededFutureWhenAlreadyStarted() {
        Configuration configuration = new Configuration();
        configuration.setHostname("127.0.0.1");
        configuration.setPort(0);
        configuration.setTransportType(TransportType.NIO);

        SocketIOServer server = new SocketIOServer(configuration);
        try {
            server.start();
            assertTrue(server.isStarted());

            Future<Void> duplicateStartFuture = server.startAsync();
            assertNotNull(duplicateStartFuture);
            assertTrue(duplicateStartFuture.isDone());
            assertTrue(duplicateStartFuture.isSuccess());
        } finally {
            server.stop();
        }
    }

    @Test
    void serverCanBeRestarted() {
        Configuration configuration = new Configuration();
        configuration.setHostname("127.0.0.1");
        configuration.setPort(0);
        configuration.setTransportType(TransportType.NIO);

        SocketIOServer server = new SocketIOServer(configuration);
        try {
            server.start();
            assertTrue(server.isStarted());
            server.stop();
            assertTrue(!server.isStarted());

            server.start();
            assertTrue(server.isStarted());
        } finally {
            server.stop();
        }
    }

    @Test
    void restartedServerPreservesHeartbeatsFirstDataTimeoutAndAckTimeouts() throws Exception {
        Configuration configuration = new Configuration();
        configuration.setHostname("127.0.0.1");
        configuration.setPort(0);
        configuration.setTransportType(TransportType.NIO);
        configuration.setFirstDataTimeout(300);
        configuration.setPingInterval(250);
        configuration.setPingTimeout(400);

        AtomicReference<SocketIOClient> connectedServerClient = new AtomicReference<>();
        CountDownLatch connectLatch = new CountDownLatch(1);
        CountDownLatch ackTimeoutLatch = new CountDownLatch(1);

        SocketIOServer server = new SocketIOServer(configuration);
        server.addConnectListener(client -> {
            connectedServerClient.set(client);
            connectLatch.countDown();
        });

        io.socket.client.Socket client = null;
        try {
            server.start();
            assertTrue(server.isStarted());
            server.stop();
            assertTrue(!server.isStarted());

            // Reset to ephemeral port and restart
            configuration.setPort(0);
            server.start();
            assertTrue(server.isStarted());
            int restartedPort = configuration.getPort();
            assertTrue(restartedPort > 0);

            // 1. Silent TCP socket must be closed by firstDataTimeout on the restarted scheduler
            try (Socket silentSocket = new Socket("127.0.0.1", restartedPort)) {
                silentSocket.setSoTimeout(2000);
                assertEquals(-1, silentSocket.getInputStream().read(),
                        "Silent socket must be reaped by firstDataTimeout after server restart");
            }

            // 2. Real Socket.IO v4 client must receive heartbeats and fire AckCallback timeouts after restart
            IO.Options options = new IO.Options();
            options.forceNew = true;
            options.reconnection = false;
            options.transports = new String[] { "websocket" };
            client = IO.socket("http://127.0.0.1:" + restartedPort, options);
            client.connect();

            assertTrue(connectLatch.await(5, TimeUnit.SECONDS), "Client must connect after server restart");
            SocketIOClient serverClient = connectedServerClient.get();
            assertNotNull(serverClient);

            serverClient.sendEvent("unansweredAckEvent", new AckCallback<String>(String.class, 1) {
                @Override
                public void onSuccess(String result) {
                }

                @Override
                public void onTimeout() {
                    ackTimeoutLatch.countDown();
                }
            }, "payload");

            // Wait > 1s (longer than pingInterval + pingTimeout = 650ms AND the 1s ACK timeout)
            assertTrue(ackTimeoutLatch.await(3, TimeUnit.SECONDS),
                    "AckCallback timeout must fire on restarted server scheduler");
            assertTrue(serverClient.isChannelOpen(),
                    "Client must remain connected across multiple ping intervals after server restart");
        } finally {
            if (client != null) {
                client.disconnect();
                client.close();
            }
            if (server.isStarted()) {
                server.stop();
            }
        }
    }
}
