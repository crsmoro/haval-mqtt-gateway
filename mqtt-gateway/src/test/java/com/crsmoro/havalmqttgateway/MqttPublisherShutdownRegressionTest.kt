package com.crsmoro.havalmqttgateway

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MqttPublisherShutdownRegressionTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun ordinaryDeferredCloseMustNotReportSuccess() {
        val publisher = MqttPublisher(temporaryFolder.newFolder(),
            GatewayConfig(true, false, "tcp://127.0.0.1:1883", "", "gwm"),
            MqttCredentials.from("", null), object : MqttPublisher.Listener {
                override fun onConnected(reconnecting: Boolean) = Unit
                override fun onDisconnected(reason: String) = Unit
                override fun onPublishComplete(envelope: TelemetryEnvelope, success: Boolean, reason: String?) = Unit
            })
        val field = MqttPublisher::class.java.getDeclaredField("client").apply { isAccessible = true }
        (field.get(publisher) as org.eclipse.paho.client.mqttv3.MqttAsyncClient).close()
        val stub = object : org.eclipse.paho.client.mqttv3.MqttAsyncClient(
            "tcp://127.0.0.1:1883", "ordinary-deferred", org.eclipse.paho.client.mqttv3.persist.MemoryPersistence()) {
            override fun close() = Unit
            override fun disconnect(quiesceTimeout: Long): org.eclipse.paho.client.mqttv3.IMqttToken =
                throw org.eclipse.paho.client.mqttv3.MqttException(
                    org.eclipse.paho.client.mqttv3.MqttException.REASON_CODE_CLIENT_DISCONNECTING.toInt())
        }
        field.set(publisher, stub)
        val done = CountDownLatch(1)
        val result = java.util.concurrent.atomic.AtomicReference<Boolean>()
        try {
            publisher.disconnect { result.set(it); done.countDown() }
            assertTrue("shutdown must be bounded", done.await(6, TimeUnit.SECONDS))
            assertEquals("ordinary deferred close was falsely reported successful", false, result.get())
        } finally { stub.close(true) }
    }

    @Test fun leaseDoesNotTransferDuringRealStalledConnackOrDeferredClose() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val receivedConnect = CountDownLatch(1)
            val releaseConnack = CountDownLatch(1)
            val brokerClosed = CountDownLatch(1)
            val broker = Thread {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 7000
                        val input = java.io.DataInputStream(socket.getInputStream())
                        if (input.readUnsignedByte() != 0x10) return@Thread
                        var length = 0
                        var multiplier = 1
                        do {
                            val digit = input.readUnsignedByte()
                            length += (digit and 127) * multiplier
                            multiplier *= 128
                        } while (digit and 128 != 0)
                        input.readFully(ByteArray(length))
                        receivedConnect.countDown()
                        if (!releaseConnack.await(6, TimeUnit.SECONDS)) return@Thread
                        socket.getOutputStream().write(byteArrayOf(0x20, 2, 0, 0))
                        socket.getOutputStream().flush()
                        while (input.read() != -1) { }
                        brokerClosed.countDown()
                    }
                } catch (_: java.io.IOException) { }
            }.apply { isDaemon = true; start() }
            val config = GatewayConfig(true, false, "tcp://127.0.0.1:${server.localPort}", "", "gwm")
            val persistence = temporaryFolder.newFolder()
            val listener = object : MqttPublisher.Listener {
                override fun onConnected(reconnecting: Boolean) = Unit
                override fun onDisconnected(reason: String) = Unit
                override fun onPublishComplete(envelope: TelemetryEnvelope, success: Boolean, reason: String?) = Unit
            }
            val lease = MqttPublisherLease<MqttPublisher> { old, completed -> old.disconnect(completed) }
            val oldService = Any()
            val recreatedService = Any()
            val oldPublisher = MqttPublisher(persistence, config, MqttCredentials.from("", null), listener)
            var createdBeforeClose = 0
            val available = CountDownLatch(1)
            val shutdown = java.util.concurrent.atomic.AtomicReference<Boolean>()
            val shutdownDone = CountDownLatch(1)
            try {
                assertSame(oldPublisher, lease.acquire(oldService) { oldPublisher })
                oldPublisher.connect()
                assertTrue("broker did not receive CONNECT", receivedConnect.await(5, TimeUnit.SECONDS))
                lease.release(oldService) { closed -> shutdown.set(closed); shutdownDone.countDown() }
                assertNull("replacement must wait while the old CONNECT has no CONNACK",
                    lease.acquire(recreatedService, {
                        createdBeforeClose++
                        MqttPublisher(persistence, config, MqttCredentials.from("", null), listener)
                    }) { available.countDown() })
                assertEquals(0, createdBeforeClose)
                val completedBeforeConnack = shutdownDone.await(500, TimeUnit.MILLISECONDS)
                assertFalse("Paho deferred shutdown was mistaken for closure; result=${shutdown.get()}, brokerClosed=${brokerClosed.count}", completedBeforeConnack)
                assertEquals(1L, available.count)

                releaseConnack.countDown()
                assertTrue("Paho did not close the old transport after CONNACK", brokerClosed.await(6, TimeUnit.SECONDS))
                assertTrue("ownership was not released after confirmed Paho close", shutdownDone.await(6, TimeUnit.SECONDS))
                assertEquals(true, shutdown.get())
                assertTrue("availability notification was not delivered", available.await(3, TimeUnit.SECONDS))
                assertNotNull(lease.acquire(recreatedService, {
                    createdBeforeClose++
                    MqttPublisher(persistence, config, MqttCredentials.from("", null), listener)
                }))
                assertEquals(1, createdBeforeClose)
            } finally {
                releaseConnack.countDown()
                server.close()
                broker.join(7000)
            }
        }
    }

    @Test fun ordinaryConnectionReceivingLateConnackIsEventuallyClosed() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val receivedConnect = CountDownLatch(1)
            val releaseConnack = CountDownLatch(1)
            val closed = CountDownLatch(1)
            val broker = Thread {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val input = java.io.DataInputStream(socket.getInputStream())
                        if (input.readUnsignedByte() != 0x10) return@Thread
                        var length = 0; var multiplier = 1
                        do { val digit = input.readUnsignedByte(); length += (digit and 127) * multiplier; multiplier *= 128 } while (digit and 128 != 0)
                        input.readFully(ByteArray(length))
                        receivedConnect.countDown()
                        if (!releaseConnack.await(5, TimeUnit.SECONDS)) return@Thread
                        socket.getOutputStream().write(byteArrayOf(0x20, 2, 0, 0)); socket.getOutputStream().flush()
                        while (input.read() != -1) { }
                        closed.countDown()
                    }
                } catch (_: java.io.IOException) { }
            }.apply { isDaemon = true; start() }
            val connected = CountDownLatch(1)
            val publisher = MqttPublisher(temporaryFolder.newFolder(),
                GatewayConfig(true, false, "tcp://127.0.0.1:${server.localPort}", "", "gwm"),
                MqttCredentials.from("", null), object : MqttPublisher.Listener {
                    override fun onConnected(reconnecting: Boolean) { connected.countDown() }
                    override fun onDisconnected(reason: String) = Unit
                    override fun onPublishComplete(envelope: TelemetryEnvelope, success: Boolean, reason: String?) = Unit
                })
            try {
                publisher.connect()
                assertTrue("broker did not receive CONNECT", receivedConnect.await(5, TimeUnit.SECONDS))
                val done = CountDownLatch(1)
                publisher.disconnect { done.countDown() }
                assertFalse("shutdown must not transfer ownership while CONNACK is outstanding", done.await(500, TimeUnit.MILLISECONDS))
                releaseConnack.countDown()
                assertTrue("shutdown did not finish after late CONNACK", done.await(6, TimeUnit.SECONDS))
                assertTrue("late connection remained open", closed.await(4, TimeUnit.SECONDS))
                assertEquals("stopped publisher delivered onConnected", 1L, connected.count)
            } finally {
                releaseConnack.countDown()
                server.close()
                broker.join(6000)
            }
        }
    }

    @Test fun ordinaryConnectionWaitingForConnackKeepsLeaseUntilSocketCloses() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val receivedConnect = CountDownLatch(1)
            val release = CountDownLatch(1)
            val broker = Thread {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    if (socket.getInputStream().read() == 0x10) receivedConnect.countDown()
                    release.await(8, TimeUnit.SECONDS)
                }
            }.apply { isDaemon = true; start() }
            val publisher = MqttPublisher(temporaryFolder.newFolder(),
                GatewayConfig(true, false, "tcp://127.0.0.1:${server.localPort}", "", "gwm"),
                MqttCredentials.from("", null), object : MqttPublisher.Listener {
                    override fun onConnected(reconnecting: Boolean) = Unit
                    override fun onDisconnected(reason: String) = Unit
                    override fun onPublishComplete(envelope: TelemetryEnvelope, success: Boolean, reason: String?) = Unit
                })
            try {
                publisher.connect()
                assertTrue("broker did not receive CONNECT", receivedConnect.await(5, TimeUnit.SECONDS))
                val done = CountDownLatch(1)
                publisher.disconnect { done.countDown() }
                assertFalse("ownership must remain reserved while CONNACK is stalled", done.await(500, TimeUnit.MILLISECONDS))
                release.countDown()
                assertTrue("socket closure did not complete shutdown", done.await(15, TimeUnit.SECONDS))
            } finally {
                release.countDown()
                broker.join(5000)
            }
        }
    }
}
