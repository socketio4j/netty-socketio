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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import com.socketio4j.socketio.metrics.SocketIOMetrics;
import com.socketio4j.socketio.nativeio.TransportType;

/**
 * Basic configuration class, contains only primitive, String and enum types
 * as fields. Used as a base class for Configuration
 * and for extends context configuration in other modules like spring-boot, etc.
 */
public abstract class BasicConfiguration {
    protected String context = "/socket.io";

    protected List<Transport> transports = Arrays.asList(Transport.WEBSOCKET, Transport.POLLING);

    protected int bossThreads = 0; // 0 = current_processors_amount * 2
    protected int workerThreads = 0; // 0 = current_processors_amount * 2

    protected TransportType transportType =  TransportType.AUTO;

    protected boolean allowCustomRequests = false;

    protected int upgradeTimeout = 10000;
    protected int pingTimeout = 60000;
    protected int pingInterval = 25000;
    protected int firstDataTimeout = 5000;

    protected int maxHttpContentLength = 64 * 1024;
    protected int maxFramePayloadLength = 64 * 1024;
    protected int maxBinaryPacketPayloadLength = 0;
    protected int binaryPacketTimeout = 0;
    protected int maxConnectionCount = 0;
    protected int maxPendingPackets = 10000;

    protected String packagePrefix;
    protected String hostname;
    protected int port = -1;

    protected String allowHeaders;

    protected boolean preferDirectBuffer = true;

    protected AckMode ackMode = AckMode.AUTO_SUCCESS_ONLY;

    protected boolean addVersionHeader = true;

    protected String origin;

    protected Set<String> allowedOrigins = Collections.emptySet();

    private List<Pattern> allowedOriginPatterns = Collections.emptyList();

    protected boolean enableCors = true;

    protected boolean httpCompression = true;

    protected boolean websocketCompression = true;
    protected int decompressionBufferSize = 0;


    protected boolean randomSession = false;

    protected boolean needClientAuth = false;
    protected boolean metricsEnabled = false;
    protected SocketIOMetrics metrics = SocketIOMetrics.noop();
    protected boolean micrometerHistogramEnabled = false;

    public SocketIOMetrics getMetrics() {
        return metrics;
    }

    public void setMetrics(SocketIOMetrics metrics) {
        Objects.requireNonNull(metrics);
        this.metrics = metrics;
    }

    public boolean isMetricsEnabled() {
        return metricsEnabled;
    }


    public void setMetricsEnabled(boolean metricsEnabled) {
        this.metricsEnabled = metricsEnabled;
    }


    public boolean isMicrometerHistogramEnabled() {
        return micrometerHistogramEnabled;
    }

    public void setMicrometerHistogramEnabled(boolean micrometerHistogramEnabled) {
        this.micrometerHistogramEnabled = micrometerHistogramEnabled;
    }

    protected BasicConfiguration() {
    }

    protected BasicConfiguration(BasicConfiguration conf) {
        setBossThreads(conf.getBossThreads());
        setWorkerThreads(conf.getWorkerThreads());
        setTransportType(conf.getTransportType());
        setPingInterval(conf.getPingInterval());
        setPingTimeout(conf.getPingTimeout());
        setFirstDataTimeout(conf.getFirstDataTimeout());

        setHostname(conf.getHostname());
        setPort(conf.getPort());

        setContext(conf.getContext());
        setAllowCustomRequests(conf.isAllowCustomRequests());

        setTransports(conf.getTransports().toArray(new Transport[0]));
        setMaxHttpContentLength(conf.getMaxHttpContentLength());
        setMaxConnectionCount(conf.getMaxConnectionCount());
        setPackagePrefix(conf.getPackagePrefix());

        setPreferDirectBuffer(conf.isPreferDirectBuffer());
        setAckMode(conf.getAckMode());
        setMaxFramePayloadLength(conf.getMaxFramePayloadLength());
        setMaxBinaryPacketPayloadLength(conf.getMaxBinaryPacketPayloadLength());
        setBinaryPacketTimeout(conf.getBinaryPacketTimeout());
        setMaxPendingPackets(conf.getMaxPendingPackets());
        setUpgradeTimeout(conf.getUpgradeTimeout());

        setAddVersionHeader(conf.isAddVersionHeader());
        setOrigin(conf.getOrigin());
        setAllowedOrigins(conf.getAllowedOrigins());
        setEnableCors(conf.isEnableCors());
        setAllowHeaders(conf.getAllowHeaders());

        setHttpCompression(conf.isHttpCompression());
        setWebsocketCompression(conf.isWebsocketCompression());
        setDecompressionBufferSize(conf.getDecompressionBufferSize());
        setRandomSession(conf.randomSession);
        setNeedClientAuth(conf.isNeedClientAuth());
        setMetrics(conf.getMetrics());
        setMetricsEnabled(conf.isMetricsEnabled());
        setMicrometerHistogramEnabled(conf.isMicrometerHistogramEnabled());
    }

    public String getHostname() {
        return hostname;
    }

    /**
     * Optional parameter. If not set then bind address
     * will be 0.0.0.0 or ::0
     *
     * @param hostname - name of host
     */
    public void setHostname(String hostname) {
        this.hostname = hostname;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public int getBossThreads() {
        return bossThreads;
    }

    public void setBossThreads(int bossThreads) {
        this.bossThreads = bossThreads;
    }

    public int getWorkerThreads() {
        return workerThreads;
    }

    public void setWorkerThreads(int workerThreads) {
        this.workerThreads = workerThreads;
    }

    /**
     * Ping interval
     *
     * @param heartbeatIntervalSecs - time in milliseconds
     */
    public void setPingInterval(int heartbeatIntervalSecs) {
        this.pingInterval = heartbeatIntervalSecs;
    }

    public int getPingInterval() {
        return pingInterval;
    }

    /**
     * Ping timeout
     * Use <code>0</code> to disable it
     *
     * @param heartbeatTimeoutSecs - time in milliseconds
     */
    public void setPingTimeout(int heartbeatTimeoutSecs) {
        this.pingTimeout = heartbeatTimeoutSecs;
    }

    public int getPingTimeout() {
        return pingTimeout;
    }

    public boolean isHeartbeatsEnabled() {
        return pingTimeout > 0;
    }

    public String getContext() {
        return context;
    }

    public void setContext(String context) {
        this.context = context;
    }

    public boolean isAllowCustomRequests() {
        return allowCustomRequests;
    }

    /**
     * Allow to service custom requests differs from socket.io protocol.
     * In this case it's necessary to add own handler which handle them
     * to avoid hang connections.
     * Default is {@code false}
     *
     * @param allowCustomRequests - {@code true} to allow
     */
    public void setAllowCustomRequests(boolean allowCustomRequests) {
        this.allowCustomRequests = allowCustomRequests;
    }

    /**
     * Set maximum http content length limit
     *
     * @param value the maximum length of the aggregated http content.
     */
    public void setMaxHttpContentLength(int value) {
        this.maxHttpContentLength = value;
    }

    public int getMaxHttpContentLength() {
        return maxHttpContentLength;
    }

    /**
     * Maximum number of concurrent connected clients allowed.
     * Value &lt;= 0 means unlimited (default is 0).
     *
     * @return max connection count
     */
    public int getMaxConnectionCount() {
        return maxConnectionCount;
    }

    /**
     * Set the maximum number of concurrent connected clients.
     * Value &lt;= 0 means unlimited.
     *
     * @param maxConnectionCount max number of clients
     */
    public void setMaxConnectionCount(int maxConnectionCount) {
        this.maxConnectionCount = maxConnectionCount;
    }

    /**
     * Transports supported by server
     *
     * @param transports - list of transports
     */
    public void setTransports(Transport... transports) {
        if (transports.length == 0) {
            throw new IllegalArgumentException("Transports list can't be empty");
        }
        this.transports = Arrays.asList(transports);
    }

    public List<Transport> getTransports() {
        return transports;
    }

    /**
     * Package prefix for sending json-object from client
     * without full class name.
     * <p>
     * With defined package prefix socket.io client
     * just need to define '@class: 'SomeType'' in json object
     * instead of '@class: 'com.full.package.name.SomeType''
     *
     * @param packagePrefix - prefix string
     *
     */
    public void setPackagePrefix(String packagePrefix) {
        this.packagePrefix = packagePrefix;
    }

    public String getPackagePrefix() {
        return packagePrefix;
    }

    /**
     * Buffer allocation method used during packet encoding.
     * Default is {@code true}
     *
     * @param preferDirectBuffer {@code true} if a direct buffer should be tried to be used as target for
     *                           the encoded messages. If {@code false} is used it will allocate a heap
     *                           buffer, which is backed by an byte array.
     */
    public void setPreferDirectBuffer(boolean preferDirectBuffer) {
        this.preferDirectBuffer = preferDirectBuffer;
    }

    public boolean isPreferDirectBuffer() {
        return preferDirectBuffer;
    }

    /**
     * Auto ack-response mode
     * Default is {@code AckMode.AUTO_SUCCESS_ONLY}
     *
     * @param ackMode - ack mode
     * @see AckMode
     */
    public void setAckMode(AckMode ackMode) {
        this.ackMode = ackMode;
    }

    public AckMode getAckMode() {
        return ackMode;
    }

    /**
     * Set maximum websocket frame content length limit
     *
     * @param maxFramePayloadLength - length
     */
    public void setMaxFramePayloadLength(int maxFramePayloadLength) {
        this.maxFramePayloadLength = maxFramePayloadLength;
    }

    public int getMaxFramePayloadLength() {
        return maxFramePayloadLength;
    }

    /**
     * Set maximum cumulative payload length in bytes allowed across the JSON header
     * and all binary attachments of a single inbound binary Socket.IO packet
     * ({@code BINARY_EVENT} or {@code BINARY_ACK}).
     * <p>
     * Values {@code <= 0} (the default) automatically derive the limit as
     * {@code Math.max(4 MiB, Math.max(maxFramePayloadLength, maxHttpContentLength) * 2L)}.
     *
     * @param maxBinaryPacketPayloadLength maximum cumulative binary packet payload bytes,
     *                                     or {@code <= 0} for automatic sizing
     */
    public void setMaxBinaryPacketPayloadLength(int maxBinaryPacketPayloadLength) {
        this.maxBinaryPacketPayloadLength = maxBinaryPacketPayloadLength;
    }

    public int getMaxBinaryPacketPayloadLength() {
        return maxBinaryPacketPayloadLength;
    }

    /**
     * Set maximum time in milliseconds to wait for all attachment frames of an inbound
     * binary Socket.IO packet before discarding the incomplete packet and releasing
     * its buffered memory.
     * <p>
     * Values {@code <= 0} (the default) automatically fall back to {@link #getPingTimeout()}
     * when positive, or {@code 60000} ms otherwise.
     *
     * @param binaryPacketTimeout timeout in milliseconds, or {@code <= 0} for automatic sizing
     */
    public void setBinaryPacketTimeout(int binaryPacketTimeout) {
        this.binaryPacketTimeout = binaryPacketTimeout;
    }

    public int getBinaryPacketTimeout() {
        return binaryPacketTimeout;
    }

    /**
     * Set maximum pending packets in the queue for a single client before
     * backpressure disconnects the slow consumer.
     * Set to 0 or negative for unbounded queue (not recommended in production).
     *
     * @param maxPendingPackets - maximum pending packets limit
     */
    public void setMaxPendingPackets(int maxPendingPackets) {
        this.maxPendingPackets = maxPendingPackets;
    }

    public int getMaxPendingPackets() {
        return maxPendingPackets;
    }

    /**
     * Transport upgrade timeout in milliseconds
     *
     * @param upgradeTimeout - upgrade timeout
     */
    public void setUpgradeTimeout(int upgradeTimeout) {
        this.upgradeTimeout = upgradeTimeout;
    }

    public int getUpgradeTimeout() {
        return upgradeTimeout;
    }

    /**
     * Adds <b>Server</b> header with lib version to http response.
     * <p>
     * Default is <code>true</code>
     *
     * @param addVersionHeader - <code>true</code> to add header
     */
    public void setAddVersionHeader(boolean addVersionHeader) {
        this.addVersionHeader = addVersionHeader;
    }

    public boolean isAddVersionHeader() {
        return addVersionHeader;
    }

    /**
     * Set <b>Access-Control-Allow-Origin</b> header value for http each
     * response.
     * Default is <code>null</code>
     * <p>
     * If value is <code>null</code> then request <b>ORIGIN</b> header value used.
     *
     * @param origin - origin
     */
    public void setOrigin(String origin) {
        this.origin = origin;
    }

    public String getOrigin() {
        return origin;
    }

    /**
     * Origins allowed to send credentialed cross-origin requests and to open
     * cross-origin websocket connections.
     * <p>
     * When empty, the request <b>ORIGIN</b> header is still echoed back in the
     * <b>Access-Control-Allow-Origin</b> header, but without
     * <b>Access-Control-Allow-Credentials</b>, and cross-origin websocket
     * handshakes are not restricted.
     * <p>
     * Entries are matched against the full origin and may contain <code>*</code>
     * as a wildcard for any part of the host or port, for example
     * <code>https://*.example.com</code> or <code>http://localhost:*</code>.
     *
     * @param allowedOrigins - allowed origins
     */
    public void setAllowedOrigins(Set<String> allowedOrigins) {
        if (allowedOrigins == null || allowedOrigins.isEmpty()) {
            this.allowedOrigins = Collections.emptySet();
            this.allowedOriginPatterns = Collections.emptyList();
            return;
        }

        this.allowedOrigins = Collections.unmodifiableSet(new LinkedHashSet<>(allowedOrigins));

        List<Pattern> patterns = new ArrayList<>();
        for (String allowedOrigin : this.allowedOrigins) {
            if (allowedOrigin != null && allowedOrigin.indexOf('*') >= 0) {
                patterns.add(compileOriginPattern(allowedOrigin));
            }
        }
        this.allowedOriginPatterns = Collections.unmodifiableList(patterns);
    }

    private static Pattern compileOriginPattern(String allowedOrigin) {
        StringBuilder regex = new StringBuilder();
        int start = 0;
        int wildcard;
        while ((wildcard = allowedOrigin.indexOf('*', start)) >= 0) {
            regex.append(Pattern.quote(allowedOrigin.substring(start, wildcard)));
            // a wildcard never spans the scheme separator or a path
            regex.append("[^/]*");
            start = wildcard + 1;
        }
        regex.append(Pattern.quote(allowedOrigin.substring(start)));
        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE);
    }

    public Set<String> getAllowedOrigins() {
        return allowedOrigins;
    }

    public boolean isOriginAllowed(String requestOrigin) {
        if (allowedOrigins.isEmpty()) {
            return true;
        }
        if (requestOrigin == null) {
            return false;
        }
        for (String allowedOrigin : allowedOrigins) {
            if (allowedOrigin.equalsIgnoreCase(requestOrigin)) {
                return true;
            }
        }
        for (Pattern pattern : allowedOriginPatterns) {
            if (pattern.matcher(requestOrigin).matches()) {
                return true;
            }
        }
        return false;
    }

    /**
     * cors dispose
     * <p>
     * Default is <code>true</code>
     *
     * @param enableCors enableCors
     */
    public void setEnableCors(boolean enableCors) {
        this.enableCors = enableCors;
    }

    public boolean isEnableCors() {
        return enableCors;
    }

    public TransportType getTransportType() {
        return transportType;
    }

    public void setTransportType(TransportType transportType) {
        this.transportType = transportType;
    }

    /**
     * Set the response Access-Control-Allow-Headers
     *
     * @param allowHeaders - allow headers
     *
     */
    public void setAllowHeaders(String allowHeaders) {
        this.allowHeaders = allowHeaders;
    }

    public String getAllowHeaders() {
        return allowHeaders;
    }

    /**
     * Timeout between channel opening and first data transfer
     * Helps to avoid 'silent channel' attack and prevents
     * 'Too many open files' problem in this case
     *
     * @param firstDataTimeout - timeout value
     */
    public void setFirstDataTimeout(int firstDataTimeout) {
        this.firstDataTimeout = firstDataTimeout;
    }

    public int getFirstDataTimeout() {
        return firstDataTimeout;
    }

    /**
     * Activate http protocol compression. Uses {@code gzip} or
     * {@code deflate} encoding choice depends on the {@code "Accept-Encoding"} header value.
     * <p>
     * Default is <code>true</code>
     *
     * @param httpCompression - <code>true</code> to use http compression
     */
    public void setHttpCompression(boolean httpCompression) {
        this.httpCompression = httpCompression;
    }

    public boolean isHttpCompression() {
        return httpCompression;
    }

    /**
     * Activate websocket protocol compression.
     * Uses {@code permessage-deflate} encoding only.
     * <p>
     * Default is <code>true</code>
     *
     * @param websocketCompression - <code>true</code> to use websocket compression
     */
    public void setWebsocketCompression(boolean websocketCompression) {
        this.websocketCompression = websocketCompression;
    }

    public int getDecompressionBufferSize() {
        return decompressionBufferSize;
    }

    /**
     * Set the maximum decompression buffer size for WebSocket compression.
     * Used to limit memory consumption during WebSocket message decompression.
     * <p>
     * Default is <code>65536</code> (64 KB). Set to <code>0</code> for unlimited.
     *
     * `@param` decompressionBufferSize - buffer size in bytes, or 0 for [unlimited/default]
     */
    public void setDecompressionBufferSize(int decompressionBufferSize) {
        if (decompressionBufferSize < 0) {
            throw new IllegalArgumentException("decompressionBufferSize must be non-negative");
        }
        this.decompressionBufferSize = decompressionBufferSize;
    }

    public boolean isWebsocketCompression() {
        return websocketCompression;
    }

    public boolean isRandomSession() {
        return randomSession;
    }

    public void setRandomSession(boolean randomSession) {
        this.randomSession = randomSession;
    }

    /**
     * Enable/disable client authentication.
     * Has no effect unless a trust store has been provided.
     * <p>
     * Default is <code>false</code>
     *
     * @param needClientAuth - <code>true</code> to use client authentication
     */
    public void setNeedClientAuth(boolean needClientAuth) {
        this.needClientAuth = needClientAuth;
    }

    public boolean isNeedClientAuth() {
        return needClientAuth;
    }

}
