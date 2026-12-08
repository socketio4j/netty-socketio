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
/*
 * @(#)WebSocketTransportTest.java 2018. 5. 23.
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
package com.socketio4j.socketio.transport;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.socketio4j.socketio.Transport;
import com.socketio4j.socketio.handler.ClientHead;
import com.socketio4j.socketio.handler.ClientsBox;
import com.socketio4j.socketio.protocol.EngineIOVersion;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.UUID;
import java.util.Collections;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;

/**
 * @author hangsu.cho@navercorp.com
 *
 */

public class WebSocketTransportTest {

  /**
   * Test method for {@link com.socketio4j.socketio.transport.WebSocketTransport#channelRead()}.
   */
  @Test
  public void testCloseFrame() {
    EmbeddedChannel channel = createChannel();

    channel.writeInbound(new CloseWebSocketFrame());
    Object msg = channel.readOutbound();

    // https://tools.ietf.org/html/rfc6455#section-5.5.1
    // If an endpoint receives a Close frame and did not previously send a Close frame, the endpoint
    // MUST send a Close frame in response.
    assertTrue(msg instanceof CloseWebSocketFrame);
  }

  @Test
  public void testBinaryWebSocketFrameHandling() {
    EmbeddedChannel channel = createChannel();
    byte[] largePayload = new byte[65536]; // 64KB binary attachment
    largePayload[0] = 4; // MESSAGE
    largePayload[1] = 5; // BINARY_EVENT

    io.netty.buffer.ByteBuf buf = Unpooled.copiedBuffer(largePayload);
    BinaryWebSocketFrame frame = new BinaryWebSocketFrame(buf);

    channel.writeInbound(frame);
    assertTrue(channel.isOpen(), "Channel should stay open after receiving binary WebSocket frame");
    frame.release();
    assertEquals(0, buf.refCnt(), "ByteBuf reference count should be 0 after releasing frame");
  }

  @Test
  public void shouldCloseOnlyTheSecondWebSocketForASession() {
    UUID sessionId = UUID.randomUUID();
    ClientsBox clientsBox = mock(ClientsBox.class);
    ClientHead clientHead = mock(ClientHead.class);
    EmbeddedChannel secondChannel = new EmbeddedChannel();

    when(clientsBox.get(sessionId)).thenReturn(clientHead);
    when(clientHead.tryBindWebSocketChannel(secondChannel)).thenReturn(false);

    WebSocketTransport transport = new WebSocketTransport(false, null, null, null, clientsBox);

    transport.connectClient(secondChannel, sessionId);

    assertTrue(!secondChannel.isOpen(), "The newly opened duplicate WebSocket must be closed");
    verify(clientHead, never()).disconnect();
    verify(clientsBox, never()).removeClient(eq(sessionId), any(ClientHead.class));
  }

  @Test
  public void shouldPreserveReplacementWhenClosingOldClient() throws Exception {
    UUID sessionId = UUID.randomUUID();
    ClientsBox clientsBox = new ClientsBox();
    ClientHead oldClient = mock(ClientHead.class);
    ClientHead replacement = mock(ClientHead.class);
    when(oldClient.getSessionId()).thenReturn(sessionId);
    when(replacement.getSessionId()).thenReturn(sessionId);
    clientsBox.addClient(oldClient);
    doAnswer(invocation -> {
      clientsBox.removeClient(sessionId);
      clientsBox.addClient(replacement);
      return Collections.emptySet();
    }).when(oldClient).getNamespaces();
    EmbeddedChannel channel = new EmbeddedChannel();
    WebSocketTransport transport = new WebSocketTransport(false, null, null, null, clientsBox);

    java.lang.reflect.Method close = WebSocketTransport.class.getDeclaredMethod("closeClient", UUID.class, io.netty.channel.Channel.class);
    close.setAccessible(true);
    close.invoke(transport, sessionId, channel);

    assertTrue(!channel.isOpen());
    verify(oldClient).disconnect();
    assertSame(replacement, clientsBox.get(sessionId));
    assertEquals(1, clientsBox.getClientsCount());
  }

  @Test
  public void shouldKeepClientWithNamespacesWhenClosingChannel() throws Exception {
    UUID sessionId = UUID.randomUUID();
    ClientsBox clientsBox = new ClientsBox();
    ClientHead client = mock(ClientHead.class);
    when(client.getSessionId()).thenReturn(sessionId);
    when(client.getNamespaces()).thenReturn(Collections.singleton(mock(com.socketio4j.socketio.namespace.Namespace.class)));
    clientsBox.addClient(client);
    EmbeddedChannel channel = new EmbeddedChannel();
    WebSocketTransport transport = new WebSocketTransport(false, null, null, null, clientsBox);

    java.lang.reflect.Method close = WebSocketTransport.class.getDeclaredMethod("closeClient", UUID.class, io.netty.channel.Channel.class);
    close.setAccessible(true);
    close.invoke(transport, sessionId, channel);

    assertTrue(!channel.isOpen());
    verify(client, never()).disconnect();
    assertSame(client, clientsBox.get(sessionId));
    assertEquals(1, clientsBox.getClientsCount());
  }

  @Test
  public void testChannelWritabilityChangedFlushesClient() throws Exception {
    ClientsBox clientsBox = mock(ClientsBox.class);
    ClientHead clientHead = mock(ClientHead.class);
    WebSocketTransport transport = new WebSocketTransport(false, null, null, null, clientsBox);

    EmbeddedChannel channel = new EmbeddedChannel(transport);
    when(clientsBox.get(channel)).thenReturn(clientHead);
    when(clientHead.isTransportChannel(channel, Transport.WEBSOCKET)).thenReturn(true);

    transport.channelWritabilityChanged(channel.pipeline().firstContext());

    verify(clientHead).flush(Transport.WEBSOCKET);
  }

  @Test
  public void testChannelInactiveDoesNotQueueDisconnectPacketOnDeadSession() throws Exception {
    ClientsBox clientsBox = mock(ClientsBox.class);
    ClientHead clientHead = mock(ClientHead.class);
    WebSocketTransport transport = new WebSocketTransport(false, null, null, null, clientsBox);

    EmbeddedChannel channel = new EmbeddedChannel(transport);
    when(clientsBox.get(channel)).thenReturn(clientHead);
    when(clientHead.isTransportChannel(channel, Transport.WEBSOCKET)).thenReturn(true);

    channel.close();

    verify(clientHead).onChannelDisconnect();
    verify(clientHead, never()).send(any());
  }

  @Test
  public void testUnauthenticatedAndMalformedWebSocketHttpRequestsCloseSocketsAndFreeSlots() throws Exception {
    com.socketio4j.socketio.Configuration config = new com.socketio4j.socketio.Configuration();
    config.setHostname("127.0.0.1");
    config.setPort(0);
    config.setMaxConnectionCount(1);
    com.socketio4j.socketio.SocketIOServer server = new com.socketio4j.socketio.SocketIOServer(config);
    server.start();
    try {
      int port = config.getPort();

      // Vector A: subpath /socket.io/foo?transport=websocket must return 400 and close TCP socket
      String respSubpath = sendRawHttpAndAssertEof(port,
          "GET /socket.io/foo?transport=websocket HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
      assertTrue(respSubpath.startsWith("HTTP/1.1 400"), "Expected 400 on subpath, got: " + respSubpath);

      // Vector B: plain GET /socket.io/?EIO=4&transport=websocket without Upgrade must return 400 and close
      String respNoUpgrade = sendRawHttpAndAssertEof(port,
          "GET /socket.io/?EIO=4&transport=websocket HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
      assertTrue(respNoUpgrade.startsWith("HTTP/1.1 400"), "Expected 400 without Upgrade, got: " + respNoUpgrade);

      // Vector C: unsupported Sec-WebSocket-Version: 99 must return 426, close socket, and free maxConnectionCount slot
      String respUnsupportedVer = sendRawHttpAndAssertEof(port,
          "GET /socket.io/?EIO=4&transport=websocket HTTP/1.1\r\n"
              + "Host: 127.0.0.1\r\n"
              + "Upgrade: websocket\r\n"
              + "Connection: Upgrade\r\n"
              + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
              + "Sec-WebSocket-Version: 99\r\n\r\n");
      assertTrue(respUnsupportedVer.startsWith("HTTP/1.1 426"), "Expected 426 on unsupported WS version, got: " + respUnsupportedVer);

      // Vector D: OPTIONS preflight on transport=websocket must respond 200 and close socket
      String respOptions = sendRawHttpAndAssertEof(port,
          "OPTIONS /socket.io/?EIO=4&transport=websocket HTTP/1.1\r\n"
              + "Host: 127.0.0.1\r\n"
              + "Origin: http://localhost:3000\r\n\r\n");
      assertTrue(respOptions.startsWith("HTTP/1.1 200"), "Expected 200 on OPTIONS preflight, got: " + respOptions);

      // Prove maxConnectionCount=1 slot was NOT leaked by any of the rejected requests above
      String validPollingHandshake = sendRawHttpAndAssertEof(port,
          "GET /socket.io/?EIO=4&transport=polling HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
      assertTrue(validPollingHandshake.startsWith("HTTP/1.1 200"),
          "Valid client must still be accepted under maxConnectionCount=1, got: " + validPollingHandshake);
    } finally {
      server.stop();
    }
  }

  private static String sendRawHttpAndAssertEof(int port, String rawRequest) throws Exception {
    try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
      socket.setSoTimeout(3000);
      socket.getOutputStream().write(rawRequest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      socket.getOutputStream().flush();
      java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
      byte[] chunk = new byte[1024];
      int read;
      // read() only returns -1 when the server actually closes the TCP connection (FIN)
      while ((read = socket.getInputStream().read(chunk)) != -1) {
        buf.write(chunk, 0, read);
      }
      return new String(buf.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }
  }

  private EmbeddedChannel createChannel() {
    ClientsBox clientsBox = mock(ClientsBox.class);
    ClientHead clientHead = mock(ClientHead.class);
    when(clientsBox.get(any(io.netty.channel.Channel.class))).thenReturn(clientHead);
    when(clientHead.getEngineIOVersion()).thenReturn(EngineIOVersion.V4);

    return new EmbeddedChannel(new WebSocketTransport(false, null, null, null, clientsBox) {
      @Override
      public void channelInactive(ChannelHandlerContext ctx) throws Exception {}
    });
  }

}
