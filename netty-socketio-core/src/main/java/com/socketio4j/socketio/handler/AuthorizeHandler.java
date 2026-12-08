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
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.socketio4j.socketio.AuthorizationResult;
import com.socketio4j.socketio.Configuration;
import com.socketio4j.socketio.Disconnectable;
import com.socketio4j.socketio.DisconnectableHub;
import com.socketio4j.socketio.HandshakeData;
import com.socketio4j.socketio.SocketIOClient;
import com.socketio4j.socketio.Transport;
import com.socketio4j.socketio.ack.AckManager;
import com.socketio4j.socketio.annotation.Internal;
import com.socketio4j.socketio.messages.HttpErrorMessage;
import com.socketio4j.socketio.namespace.Namespace;
import com.socketio4j.socketio.namespace.NamespacesHub;
import com.socketio4j.socketio.protocol.AuthPacket;
import com.socketio4j.socketio.protocol.EngineIOVersion;
import com.socketio4j.socketio.protocol.Packet;
import com.socketio4j.socketio.protocol.PacketType;
import com.socketio4j.socketio.scheduler.CancelableScheduler;
import com.socketio4j.socketio.scheduler.SchedulerKey;
import com.socketio4j.socketio.scheduler.SchedulerKey.Type;
import com.socketio4j.socketio.store.Store;
import com.socketio4j.socketio.store.StoreFactory;
import com.socketio4j.socketio.store.event.ConnectMessage;
import com.socketio4j.socketio.store.event.EventType;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.cookie.Cookie;
import io.netty.handler.codec.http.cookie.ServerCookieDecoder;

import static io.netty.handler.codec.http.HttpVersion.HTTP_1_1;

@Internal
@Sharable
public class AuthorizeHandler extends ChannelInboundHandlerAdapter implements Disconnectable {

    private static final Logger log = LoggerFactory.getLogger(AuthorizeHandler.class);

    private static final Set<String> SENSITIVE_HEADERS =
            new HashSet<>(Arrays.asList("cookie", "authorization", "proxy-authorization", "x-api-key"));

    private final CancelableScheduler scheduler;

    private final String connectPath;
    private final Configuration configuration;
    private final NamespacesHub namespacesHub;
    private final StoreFactory storeFactory;
    private final DisconnectableHub disconnectable;
    private final AckManager ackManager;
    private final ClientsBox clientsBox;

    public AuthorizeHandler(String connectPath, CancelableScheduler scheduler, Configuration configuration, NamespacesHub namespacesHub, StoreFactory storeFactory,
            DisconnectableHub disconnectable, AckManager ackManager, ClientsBox clientsBox) {
        super();
        this.connectPath = connectPath;
        this.configuration = configuration;
        this.scheduler = scheduler;
        this.namespacesHub = namespacesHub;
        this.storeFactory = storeFactory;
        this.disconnectable = disconnectable;
        this.ackManager = ackManager;
        this.clientsBox = clientsBox;
    }

    @Override
    public void channelActive(final ChannelHandlerContext ctx) throws Exception {
        log.debug("Channel activated for client: {}", ctx.channel().remoteAddress());
        SchedulerKey key = new SchedulerKey(Type.PING_TIMEOUT, ctx.channel());
        scheduler.schedule(key, () -> {
            log.debug("Ping timeout triggered for client: {}, closing channel", ctx.channel().remoteAddress());
            ctx.channel().close();
            log.debug("Client with ip {} opened channel but doesn't send any data! Channel closed!", ctx.channel().remoteAddress());
        }, configuration.getFirstDataTimeout(), TimeUnit.MILLISECONDS);
        super.channelActive(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        SchedulerKey key = new SchedulerKey(Type.PING_TIMEOUT, ctx.channel());
        scheduler.cancel(key);
        super.channelInactive(ctx);
    }

    public boolean isOriginAllowed(String origin) {
        return origin == null || configuration == null || configuration.isOriginAllowed(origin);
    }

    public String getConnectPath() {
        return connectPath;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        SchedulerKey key = new SchedulerKey(Type.PING_TIMEOUT, ctx.channel());
        scheduler.cancel(key);

        if (msg instanceof FullHttpRequest) {
            FullHttpRequest req = (FullHttpRequest) msg;
            Channel channel = ctx.channel();
            QueryStringDecoder queryDecoder = new QueryStringDecoder(req.uri());
            
            if (log.isDebugEnabled()) {
                log.debug("Processing HTTP request: {} from client: {}", req.uri(), channel.remoteAddress());
            }

            if (!configuration.isAllowCustomRequests()
                    && !queryDecoder.path().equals(connectPath)) {
                if (log.isDebugEnabled()) {
                    log.debug("Rejecting invalid path request: {} from client: {}", req.uri(), channel.remoteAddress());
                }
                HttpResponse res = new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.BAD_REQUEST);
                channel.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE);
                req.release();
                return;
            }

            if (queryDecoder.path().equals(connectPath)
                    && !hasSupportedEngineIOVersion(queryDecoder.parameters())) {
                writeAndFlushBadRequest(channel);
                req.release();
                return;
            }

            if (queryDecoder.path().equals(connectPath)
                    && !hasSupportedTransport(queryDecoder.parameters())) {
                writeAndFlushTransportError(channel, req.headers().get(HttpHeaderNames.ORIGIN));
                req.release();
                return;
            }

            // A CORS preflight is not an Engine.IO session handshake. In
            // particular it must not allocate a sid just because it has no sid.
            if (HttpMethod.OPTIONS.equals(req.method())) {
                ctx.fireChannelRead(msg);
                return;
            }

            List<String> sid = queryDecoder.parameters().get("sid");
            if (queryDecoder.path().equals(connectPath)
                    && sid == null) {
                // An Engine.IO session is opened only by a GET (including the
                // HTTP GET that upgrades to WebSocket). A POST/PUT without a
                // sid is never a handshake and must not allocate a session.
                if (!HttpMethod.GET.equals(req.method())) {
                    writeAndFlushBadRequest(channel);
                    req.release();
                    return;
                }
                if (log.isDebugEnabled()) {
                    log.debug("Processing new connection request from client: {}", channel.remoteAddress());
                }
                String origin = req.headers().get(HttpHeaderNames.ORIGIN);
                if (!authorize(ctx, channel, origin, queryDecoder.parameters(), req)) {
                    req.release();
                    return;
                }
                // forward message to polling or websocket handler to bind channel
            } else if (sid != null && queryDecoder.path().equals(connectPath)) {
                if (log.isDebugEnabled()) {
                    log.debug("Processing existing session request: {} from client: {}", sid, channel.remoteAddress());
                }
                String origin = req.headers().get(HttpHeaderNames.ORIGIN);
                if (origin != null && !configuration.isOriginAllowed(origin)) {
                    log.warn("Blocked existing session request from disallowed origin: {}, client: {}", origin, channel.remoteAddress());
                    HttpResponse res = new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.FORBIDDEN);
                    channel.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE);
                    req.release();
                    return;
                }
            }
        }
        ctx.fireChannelRead(msg);
    }

    private boolean authorize(ChannelHandlerContext ctx, Channel channel, String origin, Map<String, List<String>> params, FullHttpRequest req)
            throws IOException {
        if (log.isDebugEnabled()) {
            log.debug("Starting authorization for client: {} with origin: {}", channel.remoteAddress(), origin);
        }

        if (!clientsBox.canAcceptClient(configuration.getMaxConnectionCount())) {
            log.warn("Connection rejected for client {}: max connection count ({}) reached",
                    channel.remoteAddress(), configuration.getMaxConnectionCount());
            HttpResponse res = new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.SERVICE_UNAVAILABLE);
            channel.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE);
            return false;
        }
        
        if (origin != null && !configuration.isOriginAllowed(origin)) {
            log.warn("Blocked handshake from disallowed origin: {}, client: {}", origin, channel.remoteAddress());
            HttpResponse res = new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.FORBIDDEN);
            channel.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE);
            return false;
        }

        Map<String, List<String>> headers = sanitizeHeaders(req.headers());

        HandshakeData data = new HandshakeData(req.headers(), params,
                (InetSocketAddress) channel.remoteAddress(),
                (InetSocketAddress) channel.localAddress(),
                req.uri(), origin != null && !"null".equalsIgnoreCase(origin));

        boolean result = false;
        Map<String, Object> storeParams = Collections.emptyMap();
        try {
            AuthorizationResult authResult = configuration.getAuthorizationListener().getAuthorizationResult(data);
            result = authResult.isAuthorized();
            storeParams = authResult.getStoreParams();
            if (log.isDebugEnabled()) {
                log.debug("Authorization result: {} for client: {}", result, channel.remoteAddress());
            }
        } catch (Exception e) {
            log.error("Authorization error", e);
        }

        if (!result) {
            if (log.isDebugEnabled()) {
                log.debug("Authorization failed for client: {}, sending UNAUTHORIZED response", channel.remoteAddress());
            }
            HttpResponse res = new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.UNAUTHORIZED);
            channel.writeAndFlush(res)
                    .addListener(ChannelFutureListener.CLOSE);
            log.debug("Handshake unauthorized, query params: {} headers: {}", params, headers);
            return false;
        }

        UUID sessionId = resolveSessionId(req, channel);

        List<String> transportValue = params.get("transport");
        if (transportValue == null) {
            if (log.isDebugEnabled()) {
                log.debug("Missing transport parameter for client: {}, sending transport error", channel.remoteAddress());
            }
            log.error("Got no transports for request {}", req.uri());
            writeAndFlushTransportError(channel, origin);
            return false;
        }

        Transport transport;
        try {
            transport = Transport.valueOf(transportValue.get(0).toUpperCase());
            if (log.isDebugEnabled()) {
                log.debug("Transport resolved: {} for client: {}", transport, channel.remoteAddress());
            }
        } catch (IllegalArgumentException e) {
            if (log.isDebugEnabled()) {
                log.debug("Invalid transport value: {} for client: {}", transportValue.get(0), channel.remoteAddress());
            }
            log.error("Unknown transport for request {}", req.uri());
            writeAndFlushTransportError(channel, origin);
            return false;
        }
        if (!configuration.getTransports().contains(transport)) {
            if (log.isDebugEnabled()) {
                log.debug("Unsupported transport: {} for client: {}, sending transport error", transport, channel.remoteAddress());
            }
            log.error("Unsupported transport for request {}", req.uri());
            writeAndFlushTransportError(channel, origin);
            return false;
        }
        if (Transport.WEBSOCKET == transport
                && !req.headers().containsValue(HttpHeaderNames.UPGRADE, HttpHeaderValues.WEBSOCKET, true)) {
            if (log.isDebugEnabled()) {
                log.debug("Missing WebSocket Upgrade header for client: {}", channel.remoteAddress());
            }
            writeAndFlushBadRequest(channel);
            return false;
        }

        if (log.isDebugEnabled()) {
            log.debug("Creating client head for session: {} with transport: {} for client: {}", sessionId, transport, channel.remoteAddress());
        }
        
        ClientHead client = new ClientHead(sessionId, ackManager, disconnectable, storeFactory, data, clientsBox, transport, scheduler, configuration, params);
        Store store = client.getStore();
        storeParams.forEach(store::set);
        if (!clientsBox.tryAddClient(client, configuration.getMaxConnectionCount())) {
            storeFactory.onDisconnect(client);
            log.warn("Connection rejected for client {}: max connection count ({}) reached",
                    channel.remoteAddress(), configuration.getMaxConnectionCount());
            HttpResponse res = new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.SERVICE_UNAVAILABLE);
            channel.writeAndFlush(res).addListener(ChannelFutureListener.CLOSE);
            return false;
        }
        channel.attr(ClientHead.CLIENT).set(client);

        String[] transports = {};
        //:TODO lyjnew   Current WEBSOCKET retrun upgrade[] engine-io protocol
        // the test case line
        // https://github.com/socketio/engine.io-protocol/blob/de247df875ddcd4778d1165829c8644301750e9f/test-suite/test-suite.js#L131C43-L131C43
        if (Transport.POLLING.equals(client.getCurrentTransport())
                && configuration.getTransports().contains(Transport.WEBSOCKET)) {
            transports = new String[]{"websocket"};
            if (log.isDebugEnabled()) {
                log.debug("WebSocket upgrade available for client: {}", channel.remoteAddress());
            }
        }

        AuthPacket authPacket = new AuthPacket(sessionId, transports, configuration.getPingInterval(),
                configuration.getPingTimeout(), configuration.getMaxHttpContentLength());
        Packet packet = new Packet(PacketType.OPEN);
        packet.setData(authPacket);
        
        if (log.isDebugEnabled()) {
            log.debug("Sending OPEN packet to client: {} with session: {}", channel.remoteAddress(), sessionId);
        }
        
        client.send(packet);

        client.schedulePing();
        client.schedulePingTimeout();
        log.debug("Handshake authorized for sessionId: {}, query params: {} headers: {}", sessionId, params, headers);
        return true;
    }

    private boolean hasSupportedEngineIOVersion(Map<String, List<String>> params) {
        List<String> versions = params.get(EngineIOVersion.EIO);
        return versions != null && versions.size() == 1 && EngineIOVersion.isSupported(versions.get(0));
    }

    private boolean hasSupportedTransport(Map<String, List<String>> params) {
        List<String> transports = params.get("transport");
        if (transports == null || transports.size() != 1) {
            return false;
        }
        for (Transport transport : Transport.values()) {
            if (transport.getValue().equals(transports.get(0))) {
                return configuration.getTransports().contains(transport);
            }
        }
        return false;
    }

    private void writeAndFlushBadRequest(Channel channel) {
        channel.writeAndFlush(new DefaultHttpResponse(HTTP_1_1, HttpResponseStatus.BAD_REQUEST))
                .addListener(ChannelFutureListener.CLOSE);
    }

    private void writeAndFlushTransportError(Channel channel, String origin) {
        Map<String, Object> errorData = new HashMap<>();
        errorData.put("code", 0);
        errorData.put("message", "Transport unknown");

        channel.attr(EncoderHandler.ORIGIN).set(origin);
        channel.writeAndFlush(new HttpErrorMessage(errorData));
    }

    /**
     * This method will either generate a new random sessionId or will retrieve the value stored
     * in the "io" cookie.  Failures to parse will cause a logging warning to be generated and a
     * random uuid to be generated instead (same as not passing a cookie in the first place).
     */
    private UUID generateOrGetSessionIdFromRequest(HttpHeaders headers) {
        List<String> values = headers.getAll("io");
        if (values.size() == 1) {
            try {
                return UUID.fromString(values.get(0));
            } catch (IllegalArgumentException iaex) {
                log.warn("Malformed UUID received for session! io={}", values.get(0));
            }
        }

        for (String cookieHeader : headers.getAll(HttpHeaderNames.COOKIE)) {
            Set<Cookie> cookies = ServerCookieDecoder.LAX.decode(cookieHeader);

            for (Cookie cookie : cookies) {
                if (cookie.name().equals("io")) {
                    try {
                        return UUID.fromString(cookie.value());
                    } catch (IllegalArgumentException iaex) {
                        log.warn("Malformed UUID received for session! io={}", cookie.value());
                    }
                }
            }
        }

        return UUID.randomUUID();
    }

    private Map<String, List<String>> sanitizeHeaders(HttpHeaders reqHeaders) {
        Map<String, List<String>> headers = new HashMap<String, List<String>>(reqHeaders.names().size());
        for (String name : reqHeaders.names()) {
            if (SENSITIVE_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                headers.put(name, Collections.singletonList("[redacted]"));
                continue;
            }
            List<String> values = reqHeaders.getAll(name);
            headers.put(name, values);
        }
        return headers;
    }

    private UUID resolveSessionId(FullHttpRequest req, Channel channel) {
        UUID sessionId;
        if (configuration.isRandomSession()) {
            sessionId = UUID.randomUUID();
            if (log.isDebugEnabled()) {
                log.debug("Generated random session ID: {} for client: {}", sessionId, channel.remoteAddress());
            }
        } else {
            sessionId = this.generateOrGetSessionIdFromRequest(req.headers());
            if (clientsBox.get(sessionId) != null) {
                log.warn("Client supplied an already used session id, generating a new one");
                sessionId = UUID.randomUUID();
            }
            if (log.isDebugEnabled()) {
                log.debug("Retrieved existing session ID: {} for client: {}", sessionId, channel.remoteAddress());
            }
        }
        return sessionId;
    }

    public void connect(UUID sessionId) {
        if (log.isDebugEnabled()) {
            log.debug("Connecting client with session ID: {}", sessionId);
        }
        SchedulerKey key = new SchedulerKey(Type.PING_TIMEOUT, sessionId);
        scheduler.cancel(key);
    }

    public void connect(ClientHead client) {
        if (!client.isConnected()) {
            return;
        }
        if (log.isDebugEnabled()) {
            log.debug("Connecting client: {} to default namespace", client.getSessionId());
        }
        
        if (EngineIOVersion.V4.equals(client.getEngineIOVersion())) {
            // Socket.IO protocol v5 requires the client to explicitly send its CONNECT
            // packet. Registering the default namespace here would invoke application
            // connect listeners before authentication and make the later "40" a second
            // connection attempt.
            return;
        }

        Namespace ns = namespacesHub.get(Namespace.DEFAULT_NAME);

        if (!client.getNamespaces().contains(ns)) {
            Packet packet = new Packet(PacketType.MESSAGE);
            packet.setSubType(PacketType.CONNECT);
            if (log.isDebugEnabled()) {
                log.debug("Sending CONNECT packet to client: {}", client.getSessionId());
            }
            client.send(packet);

            configuration.getStoreFactory().eventStore().publish(EventType.CONNECT, new ConnectMessage(client.getSessionId()));

            SocketIOClient nsClient = client.addNamespaceClient(ns);
            ns.onConnect(nsClient);
            
            if (log.isDebugEnabled()) {
                log.debug("Client: {} successfully connected to default namespace", client.getSessionId());
            }
        }
    }

    @Override
    public void onDisconnect(ClientHead client) {
        if (log.isDebugEnabled()) {
            log.debug("Client disconnected: {}", client.getSessionId());
        }
        clientsBox.removeClient(client.getSessionId(), client);
    }

}
