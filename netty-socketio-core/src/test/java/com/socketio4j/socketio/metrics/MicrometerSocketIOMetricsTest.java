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
package com.socketio4j.socketio.metrics;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@DisplayName("MicrometerSocketIOMetrics Tests")
class MicrometerSocketIOMetricsTest {

    private static final String NS = "chat";

    private MeterRegistry registry;
    private MicrometerSocketIOMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MicrometerSocketIOMetrics(registry);
    }

    @AfterEach
    void tearDown() {
        metrics.close();
        registry.close();
    }

    private Counter counter(String name, String namespace) {
        return registry.get(name).tag("namespace", namespace).counter();
    }

    private Gauge gauge(String name, String namespace) {
        return registry.get(name).tag("namespace", namespace).gauge();
    }

    private Timer timer(String name, String namespace) {
        return registry.get(name).tag("namespace", namespace).timer();
    }

    @Test
    @DisplayName("Should reject a null registry")
    void shouldRejectNullRegistry() {
        assertThatThrownBy(() -> new MicrometerSocketIOMetrics(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("registry can not be null");
    }

    @Test
    @DisplayName("Should expose the registry it was built with")
    void shouldExposeRegistry() {
        assertThat(metrics.getRegistry()).isSameAs(registry);
        assertThat(metrics.registry()).isSameAs(registry);
        assertThat(MicrometerMetricsFactory.using(registry, true).getRegistry()).isSameAs(registry);
    }

    @Test
    @DisplayName("Should count received, handled and failed events")
    void shouldCountEvents() {
        metrics.eventReceived(NS);
        metrics.eventReceived(NS);
        metrics.eventHandled(NS, TimeUnit.MILLISECONDS.toNanos(20));
        metrics.eventFailed(NS);
        metrics.unknownEventReceived(NS);

        assertThat(counter("socketio.event.received", NS).count()).isEqualTo(2);
        assertThat(counter("socketio.event.handled", NS).count()).isEqualTo(1);
        assertThat(counter("socketio.event.failed", NS).count()).isEqualTo(1);
        assertThat(counter("socketio.event.unknown.total", NS).count()).isEqualTo(1);
        assertThat(timer("socketio.event.processing.time", NS).totalTime(TimeUnit.MILLISECONDS))
                .isEqualTo(20.0);
    }

    @Test
    @DisplayName("Should not record event processing time for non positive durations")
    void shouldNotRecordNonPositiveEventDuration() {
        metrics.eventHandled(NS, 0);

        assertThat(counter("socketio.event.handled", NS).count()).isEqualTo(1);
        assertThat(timer("socketio.event.processing.time", NS).count()).isZero();
    }

    @Test
    @DisplayName("Should count sent events by recipient amount and ignore empty broadcasts")
    void shouldCountSentEvents() {
        metrics.eventSent(NS, 3);
        metrics.eventSent(NS, 0);

        assertThat(counter("socketio.event.sent", NS).count()).isEqualTo(3);
    }

    @Test
    @DisplayName("Should record ack counters and latency")
    void shouldRecordAckMetrics() {
        metrics.ackSent(NS, TimeUnit.MILLISECONDS.toNanos(5));
        metrics.ackSent(NS, 0);
        metrics.ackMissing(NS);

        assertThat(counter("socketio.ack.sent", NS).count()).isEqualTo(2);
        assertThat(counter("socketio.ack.missing", NS).count()).isEqualTo(1);
        assertThat(timer("socketio.ack.latency", NS).count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should track connected clients gauge")
    void shouldTrackConnectedClients() {
        metrics.connect(NS);
        metrics.connect(NS);
        metrics.disconnect(NS);

        assertThat(counter("socketio.connect.total", NS).count()).isEqualTo(2);
        assertThat(counter("socketio.disconnect.total", NS).count()).isEqualTo(1);
        assertThat(gauge("socketio.clients.connected", NS).value()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Should track room members gauge and never drop below zero")
    void shouldTrackRoomMembers() {
        metrics.roomJoin(NS);
        metrics.roomLeave(NS);
        metrics.roomLeave(NS);

        assertThat(counter("socketio.room.join.total", NS).count()).isEqualTo(1);
        assertThat(counter("socketio.room.leave.total", NS).count()).isEqualTo(2);
        assertThat(gauge("socketio.room.members", NS).value()).isZero();
    }

    @Test
    @DisplayName("Should report the empty namespace as 'default'")
    void shouldMapEmptyNamespaceToDefault() {
        metrics.eventReceived("");
        metrics.eventHandled("", 1);
        metrics.eventFailed("");
        metrics.eventSent("", 1);
        metrics.unknownEventReceived("");
        metrics.ackSent("", 1);
        metrics.ackMissing("");
        metrics.connect("");
        metrics.disconnect("");
        metrics.roomJoin("");
        metrics.roomLeave("");

        assertThat(counter("socketio.event.received", "default").count()).isEqualTo(1);
        assertThat(counter("socketio.connect.total", "default").count()).isEqualTo(1);
        assertThat(counter("socketio.room.join.total", "default").count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should report null namespace as 'default'")
    void shouldMapNullNamespaceToDefault() {
        metrics.eventReceived(null);
        metrics.eventHandled(null, 1);
        metrics.eventFailed(null);
        metrics.eventSent(null, 1);
        metrics.unknownEventReceived(null);
        metrics.ackSent(null, 1);
        metrics.ackMissing(null);
        metrics.connect(null);
        metrics.disconnect(null);
        metrics.roomJoin(null);
        metrics.roomLeave(null);

        assertThat(counter("socketio.event.received", "default").count()).isEqualTo(1);
        assertThat(counter("socketio.connect.total", "default").count()).isEqualTo(1);
        assertThat(counter("socketio.room.join.total", "default").count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should never drop connected clients gauge below zero")
    void shouldNeverDropConnectedBelowZero() {
        metrics.disconnect(NS);
        metrics.disconnect(NS);

        assertThat(counter("socketio.disconnect.total", NS).count()).isEqualTo(2);
        assertThat(gauge("socketio.clients.connected", NS).value()).isZero();
    }

    @Test
    @DisplayName("Should keep separate meters per namespace")
    void shouldKeepSeparateMetersPerNamespace() {
        metrics.eventReceived(NS);
        metrics.eventReceived("news");

        assertThat(counter("socketio.event.received", NS).count()).isEqualTo(1);
        assertThat(counter("socketio.event.received", "news").count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should publish the distinct unknown event name estimate")
    void shouldPublishDistinctUnknownEventNameEstimate() {
        metrics.unknownEventNames(NS, null);
        metrics.unknownEventNames(NS, "first");

        // the estimate snapshot is published periodically, not on every record
        await().atMost(30, TimeUnit.SECONDS)
                .pollInterval(500, TimeUnit.MILLISECONDS)
                .untilAsserted(() -> {
                    metrics.unknownEventNames(NS, "second");
                    assertThat(gauge("socketio.event.unknown.distinct.estimate", NS).value())
                            .isGreaterThan(0.0);
                });
    }

    @Test
    @DisplayName("Should publish percentile histograms when enabled")
    void shouldPublishHistogramWhenEnabled() {
        MicrometerSocketIOMetrics histogramMetrics = MicrometerMetricsFactory.using(registry, true);
        try {
            histogramMetrics.eventHandled(NS, TimeUnit.MILLISECONDS.toNanos(3));

            assertThat(timer("socketio.event.processing.time", NS).count()).isEqualTo(1);
            assertThat(timer("socketio.event.processing.time", NS).takeSnapshot().percentileValues())
                    .isEmpty();
        } finally {
            histogramMetrics.close();
        }
    }

    @Test
    @DisplayName("Should track publish failures counter for namespace")
    void shouldTrackEventPublishFailed() {
        metrics.eventPublishFailed(NS);
        metrics.publishFailed(NS);
        metrics.eventPublishFailed(null);
        metrics.eventPublishFailed("");

        assertThat(counter("socketio.event.publish.failed", NS).count()).isEqualTo(2);
        assertThat(counter("socketio.event.publish.failed", "default").count()).isEqualTo(2);
    }

    @Test
    @DisplayName("Should ignore every call on the noop implementation")
    void shouldIgnoreCallsOnNoopMetrics() {
        SocketIOMetrics noop = SocketIOMetrics.noop();

        noop.eventReceived(NS);
        noop.eventHandled(NS, 1);
        noop.eventFailed(NS);
        noop.eventPublishFailed(NS);
        noop.publishFailed(NS);
        noop.eventSent(NS, 1);
        noop.unknownEventReceived(NS);
        noop.unknownEventNames(NS, "name");
        noop.ackSent(NS, 1);
        noop.ackMissing(NS);
        noop.connect(NS);
        noop.disconnect(NS);
        noop.roomJoin(NS);
        noop.roomLeave(NS);

        assertThat(SocketIOMetrics.noop()).isSameAs(noop);
        assertThat(registry.getMeters()).isEmpty();
    }

    @Test
    @DisplayName("Should load and record all Micrometer metrics without lz4-java or hll on runtime classpath")
    void shouldWorkWithoutLz4OrHllOnRuntimeClasspath() throws Exception {
        String classpath = System.getProperty("java.class.path");
        String[] entries = classpath.split(File.pathSeparator);
        List<URL> filteredUrls = new ArrayList<>();
        for (String entry : entries) {
            String lower = entry.toLowerCase();
            if (!lower.contains("lz4") && !lower.contains("/hll/") && !lower.endsWith(".jar!hll")
                    && !new File(entry).getName().startsWith("hll-")) {
                filteredUrls.add(new File(entry).toURI().toURL());
            }
        }

        ClassLoader parent = ClassLoader.getSystemClassLoader().getParent();
        try (URLClassLoader isolatedLoader = new URLClassLoader(
                filteredUrls.toArray(new URL[0]), parent) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("net.jpountz.") || name.startsWith("net.agkn.")) {
                    throw new ClassNotFoundException("Blocked optional/provided class: " + name);
                }
                return super.loadClass(name, resolve);
            }
        }) {
            assertThatThrownBy(() -> Class.forName("net.jpountz.xxhash.XXHashFactory", false, isolatedLoader))
                    .isInstanceOf(ClassNotFoundException.class);
            assertThatThrownBy(() -> Class.forName("net.agkn.hll.HLL", false, isolatedLoader))
                    .isInstanceOf(ClassNotFoundException.class);

            Class<?> registryInterface = Class.forName(
                    "io.micrometer.core.instrument.MeterRegistry", true, isolatedLoader);
            Class<?> simpleRegistryClass = Class.forName(
                    "io.micrometer.core.instrument.simple.SimpleMeterRegistry", true, isolatedLoader);
            Object isolatedRegistry = simpleRegistryClass.getDeclaredConstructor().newInstance();

            Class<?> factoryClass = Class.forName(
                    "com.socketio4j.socketio.metrics.MicrometerMetricsFactory", true, isolatedLoader);
            Method usingMethod = factoryClass.getMethod("using", registryInterface, boolean.class);
            Object isolatedMetrics = usingMethod.invoke(null, isolatedRegistry, true);

            Class<?> metricsClass = isolatedMetrics.getClass();
            metricsClass.getMethod("connect", String.class).invoke(isolatedMetrics, "chat");
            metricsClass.getMethod("eventReceived", String.class).invoke(isolatedMetrics, "chat");
            metricsClass.getMethod("unknownEventReceived", String.class).invoke(isolatedMetrics, "chat");
            metricsClass.getMethod("unknownEventNames", String.class, String.class)
                    .invoke(isolatedMetrics, "chat", "unexpected_client_event");
            metricsClass.getMethod("ackSent", String.class, long.class)
                    .invoke(isolatedMetrics, "chat", 15_000L);
            metricsClass.getMethod("disconnect", String.class).invoke(isolatedMetrics, "chat");
            metricsClass.getMethod("close").invoke(isolatedMetrics);
            simpleRegistryClass.getMethod("close").invoke(isolatedRegistry);
        }
    }
}
