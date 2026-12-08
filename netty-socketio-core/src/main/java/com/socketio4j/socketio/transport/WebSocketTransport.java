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
package com.socketio4j.socketio.transport;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.socketio4j.socketio.Configuration;
import com.socketio4j.socketio.SocketIOChannelInitializer;
import com.socketio4j.socketio.Transport;
import com.socketio4j.socketio.annotation.Internal;
import com.socketio4j.socketio.handler.AuthorizeHandler;
import com.socketio4j.socketio.handler.ClientHead;
import com.socketio4j.socketio.handler.ClientsBox;
import com.socketio4j.socketio.messages.PacketsMessage;
import com.socketio4j.socketio.protocol.EngineIOVersion;
import com.socketio4j.socketio.scheduler.CancelableScheduler;
import com.socketio4j.socketio.scheduler.SchedulerKey;

import io.netty.buffer.ByteBufHolder;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.CodecException;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.compression.DecompressionException;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpRequestDecoder;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CorruptedWebSocketFrameException;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocket13FrameDecoder;
import io.netty.handler.codec.http.websocketx.WebSocketCloseStatus;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;

import static io.netty.handler.codec.http.HttpVersion.HTTP_1_1;

@Internal
@Sharable
public class WebSocketTransport extends ChannelInboundHandlerAdapter {

    public static final String NAME = "websocket";

    private static final Logger log = LoggerFactory.getLogger(WebSocketTransport.class);

    private final AuthorizeHandler authorizeHandler;
    private final CancelableScheduler scheduler;
    private final Configuration configuration;
    private final ClientsBox clientsBox;

    private final boolean isSsl;

    public WebSocketTransport(boolean isSsl,
            AuthorizeHandler authorizeHandler, Configuration configuration,
            CancelableScheduler scheduler, ClientsBox clientsBox) {
        this.isSsl = isSsl;
        this.authorizeHandler = authorizeHandler;
        this.configuration = configuration;
        this.scheduler = scheduler;
        this.clientsBox = clientsBox;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (msg instanceof CloseWebSocketFrame) {
          ctx.channel().writeAndFlush(msg).addListener(ChannelFutureListener.CLOSE);
        } else if (msg instanceof PingWebSocketFrame) {
            // keep connection alive, mirror pong
            ctx.channel().writeAndFlush(new PongWebSocketFrame(((PingWebSocketFrame) msg).content().retain()));
            ((PingWebSocketFrame) msg).release();
            return;
        } else if (msg instanceof PongWebSocketFrame) {
            // ignore
            ((PongWebSocketFrame) msg).release();
            return;
        } else if (msg instanceof BinaryWebSocketFrame
                    || msg instanceof TextWebSocketFrame) {
            ByteBufHolder frame = (ByteBufHolder) msg;
            if (isOversizedFrame(frame)) {
                int payloadBytes = frame.content().readableBytes();
                frame.release();
                log.warn("WebSocket frame payload ({} bytes) exceeds maxFramePayloadLength ({} bytes), closing channel: {}",
                        payloadBytes, configuration.getMaxFramePayloadLength(), ctx.channel().remoteAddress());
                closeWithStatus(ctx, WebSocketCloseStatus.MESSAGE_TOO_BIG);
                return;
            }
            ClientHead client = clientsBox.get(ctx.channel());
            if (client == null) {
                log.debug("Client with was already disconnected. Channel closed!");
                ctx.channel().close();
                frame.release();
                return;
            }

            // WebSocketFrame is reference-counted and will be released below.
            // Retain its content since we pass it further down the pipeline.
            PacketsMessage packetsMessage = new PacketsMessage(client, frame.content().retain(),
                    Transport.WEBSOCKET, msg instanceof TextWebSocketFrame);
            try {
                firePacketsMessageToPacketHandler(ctx, packetsMessage);
            } finally {
                frame.release();
            }
        } else if (msg instanceof WebSocketFrame) {
            // Some clients may send fragmented frames (ContinuationWebSocketFrame) or other control frames.
            // Log and release to avoid leaks and to surface missing handling.
            if (log.isDebugEnabled()) {
                log.debug("Unhandled WebSocketFrame type: {}", msg.getClass().getName());
            }
            ((WebSocketFrame) msg).release();
            return;
        } else if (msg instanceof FullHttpRequest) {
            FullHttpRequest req = (FullHttpRequest) msg;
            QueryStringDecoder queryDecoder = new QueryStringDecoder(req.uri());
            String path = queryDecoder.path();
            List<String> transport = queryDecoder.parameters().get("transport");
            List<String> sid = queryDecoder.parameters().get("sid");

            if (transport != null && transport.size() == 1 && NAME.equals(transport.get(0))) {
                try {
                    String origin = req.headers().get(HttpHeaderNames.ORIGIN);
                    if (origin != null && !configuration.isOriginAllowed(origin)) {
                        log.warn("Blocked websocket request from disallowed origin: {}, client: {}", origin, ctx.channel().remoteAddress());
                        writeForbidden(ctx);
                        return;
                    }
                    if (!configuration.getTransports().contains(Transport.WEBSOCKET)) {
                        log.debug("{} transport not supported by configuration.", Transport.WEBSOCKET);
                        ctx.channel().close();
                        return;
                    }
                    if (sid != null && sid.size() == 1 && sid.get(0) != null) {
                        final UUID sessionId = UUID.fromString(sid.get(0));
                        if (clientsBox.get(sessionId) == null) {
                            writeBadRequest(ctx);
                            return;
                        }
                        handshake(ctx, sessionId, path, req);
                    } else if (sid == null) {
                        ClientHead client = ctx.channel().attr(ClientHead.CLIENT).get();
                        // first connection
                        if (client != null) {
                            handshake(ctx, client.getSessionId(), path, req);
                        }
                    } else {
                        writeBadRequest(ctx);
                    }
                } catch (IllegalArgumentException e) {
                    log.debug("Malformed WebSocket sid in {}", req.uri(), e);
                    writeBadRequest(ctx);
                } finally {
                    req.release();
                }
            } else {
                ctx.fireChannelRead(msg);
            }
        } else {
            ctx.fireChannelRead(msg);
        }
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
        ClientHead client = clientsBox.get(ctx.channel());
        if (client != null && client.isTransportChannel(ctx.channel(), Transport.WEBSOCKET)) {
            ctx.flush();
        }
        super.channelReadComplete(ctx);
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        if (ctx.channel().isWritable()) {
            ClientHead client = clientsBox.get(ctx.channel());
            if (client != null && client.isTransportChannel(ctx.channel(), Transport.WEBSOCKET)) {
                client.flush(Transport.WEBSOCKET);
            }
        }
        super.channelWritabilityChanged(ctx);
    }

    /**
     * Deliver engine/socket.io payload to {@link com.socketio4j.socketio.handler.InPacketHandler} without
     * re-entering the pipeline from the head (avoids passing {@link PacketsMessage} through {@code SslHandler}
     * and the HTTP/WebSocket frame decoder again).
     */
    private static void firePacketsMessageToPacketHandler(ChannelHandlerContext ctx, PacketsMessage packetsMessage) {
        // After WebSocket handshake, Netty replaces HttpRequestDecoder with WebSocket13FrameDecoder named "wsdecoder".
        ChannelHandlerContext codecCtx = ctx.pipeline().context(HttpRequestDecoder.class);
        if (codecCtx == null) {
            codecCtx = ctx.pipeline().context(WebSocket13FrameDecoder.class);
        }
        if (codecCtx == null) {
            codecCtx = ctx.pipeline().context(HttpServerCodec.class);
        }
        if (codecCtx != null) {
            codecCtx.fireChannelRead(packetsMessage);
        } else {
            ctx.pipeline().fireChannelRead(packetsMessage);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        final Channel channel = ctx.channel();
        ClientHead client = clientsBox.get(channel);
        if (client != null && client.isTransportChannel(ctx.channel(), Transport.WEBSOCKET)) {
            log.debug("channel inactive {}", client.getSessionId());
            client.onChannelDisconnect();
        }
        super.channelInactive(ctx);
        channel.close();
        ctx.close();
    }

    private void handshake(ChannelHandlerContext ctx, final UUID sessionId, String path, FullHttpRequest req) {
        final Channel channel = ctx.channel();

        // RFC 6455 reserves the RSV bits for negotiated WebSocket extensions (not only compression).
        // In this server, extension handling is effectively tied to WebSocketServerCompressionHandler,
        // which is installed only when websocketCompression is enabled. Keep the handshake's
        // allowExtensions flag consistent with that to avoid negotiating extensions the pipeline
        // won't actually handle.
        WebSocketServerHandshakerFactory factory =
                new WebSocketServerHandshakerFactory(getWebSocketLocation(req), null, configuration.isWebsocketCompression(), configuration.getMaxFramePayloadLength());
        WebSocketServerHandshaker handshaker = factory.newHandshaker(req);
        if (handshaker != null) {
            try {
                ChannelFuture f = handshaker.handshake(channel, req);
                f.addListener((ChannelFutureListener) future -> {
                    if (!future.isSuccess()) {
                        log.error("Can't handshake {}", sessionId, future.cause());
                        closeClient(sessionId, channel);
                        return;
                    }
                    channel.pipeline().addBefore(SocketIOChannelInitializer.WEB_SOCKET_TRANSPORT, SocketIOChannelInitializer.WEB_SOCKET_AGGREGATOR,
                            new WebSocketFrameAggregator(configuration.getMaxFramePayloadLength()));
                    connectClient(channel, sessionId);
                });
            } catch (Exception e) {
                log.warn("Can't handshake {}, {}", sessionId, e.getMessage(), e);
                closeClient(sessionId, channel);
            }
        } else {
            WebSocketServerHandshakerFactory.sendUnsupportedVersionResponse(ctx.channel());
        }
    }

    private void closeClient(UUID sessionId, Channel channel) {
        try {
            channel.close();
        } catch (Exception t) {
            log.warn("Can't close channel for sessionId: {}", sessionId, t);
        }
        ClientHead clientHead = clientsBox.get(sessionId);
        if (clientHead != null && clientHead.getNamespaces().isEmpty()) {
            clientsBox.removeClient(sessionId, clientHead);
            clientHead.disconnect();
        }
        log.info("Client with sessionId: {} was disconnected", sessionId);
    }

    void connectClient(final Channel channel, final UUID sessionId) {
        ClientHead client = clientsBox.get(sessionId);
        if (client == null) {
            log.warn("Unauthorized client with sessionId: {} with ip: {}. Channel closed!",
                        sessionId, channel.remoteAddress());
            closeClient(sessionId, channel);
            return;
        }

        if (!client.tryBindWebSocketChannel(channel)) {
            log.debug("Rejecting a second WebSocket for session {}", sessionId);
            // Engine.IO requires the new WebSocket to be closed. It must not
            // tear down the session or the WebSocket that is already bound to it.
            channel.close();
            return;
        }

        authorizeHandler.connect(client);

        if (client.getCurrentTransport() == Transport.POLLING) {
            SchedulerKey key = new SchedulerKey(SchedulerKey.Type.UPGRADE_TIMEOUT, sessionId);
            scheduler.schedule(key, new Runnable() {
                @Override
                public void run() {
                    ClientHead clientHead = clientsBox.get(sessionId);
                    if (clientHead != null) {
                        if (log.isDebugEnabled()) {
                            log.debug("client did not complete upgrade - closing transport");
                        }
                        clientHead.onChannelDisconnect();
                    }
                }
            }, configuration.getUpgradeTimeout(), TimeUnit.MILLISECONDS);
        }

        log.debug("сlient {} handshake completed", sessionId);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        if (cause instanceof TooLongFrameException
                || cause instanceof DecompressionException
                || (cause instanceof CodecException && cause.getCause() instanceof DecompressionException)) {
            log.warn("WebSocket frame decompression or size limit exceeded on channel {}: {}",
                    ctx.channel().remoteAddress(), cause.getMessage());
            closeWithStatus(ctx, WebSocketCloseStatus.MESSAGE_TOO_BIG);
            return;
        }
        if (cause instanceof CorruptedWebSocketFrameException || cause instanceof CodecException) {
            log.warn("Corrupted WebSocket frame on channel {}: {}",
                    ctx.channel().remoteAddress(), cause.getMessage());
            closeWithStatus(ctx, WebSocketCloseStatus.PROTOCOL_ERROR);
            return;
        }
        super.exceptionCaught(ctx, cause);
    }

    private boolean isOversizedFrame(ByteBufHolder frame) {
        return configuration != null
                && configuration.getMaxFramePayloadLength() > 0
                && frame.content().readableBytes() > configuration.getMaxFramePayloadLength();
    }

    private void closeWithStatus(ChannelHandlerContext ctx, WebSocketCloseStatus status) {
        if (ctx.channel().isActive()) {
            ctx.channel().writeAndFlush(new CloseWebSocketFrame(status))
                    .addListener(ChannelFutureListener.CLOSE);
        } else {
            ctx.close();
        }
    }

    private String getWebSocketLocation(HttpRequest req) {
        String protocol = "ws://";
        if (isSsl) {
            protocol = "wss://";
        }
        return protocol + req.headers().get(HttpHeaderNames.HOST) + req.uri();
    }

    private void writeBadRequest(ChannelHandlerContext ctx) {
        ctx.channel().writeAndFlush(new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.BAD_REQUEST))
                .addListener(ChannelFutureListener.CLOSE);
    }

    private void writeForbidden(ChannelHandlerContext ctx) {
        ctx.channel().writeAndFlush(new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.FORBIDDEN))
                .addListener(ChannelFutureListener.CLOSE);
    }

    private EngineIOVersion getEngineIOVersion(ClientHead client) {
        if (client != null) {
            return client.getEngineIOVersion();
        }
        return EngineIOVersion.V4;
    }

}
