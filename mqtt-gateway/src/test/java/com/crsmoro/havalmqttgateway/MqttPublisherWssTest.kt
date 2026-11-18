package com.crsmoro.havalmqttgateway

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real Paho client against a minimal local TLS/WebSocket/MQTT endpoint, not a full broker. */
class MqttPublisherWssTest {
    @get:Rule val folder = TemporaryFolder()

    private fun context(server: Boolean, trust: Boolean): SSLContext {
        val keys = KeyStore.getInstance("PKCS12")
        javaClass.getResourceAsStream("/wss-test-only.p12").use { keys.load(it, "test-only".toCharArray()) }
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        km.init(keys, "test-only".toCharArray())
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tm.init(if (trust) keys else null as KeyStore?)
        return SSLContext.getInstance("TLS").apply { init(if (server) km.keyManagers else null, tm.trustManagers, null) }
    }

    private fun frame(input: DataInputStream): ByteArray {
        val opcode = input.readUnsignedByte()
        assertEquals(2, opcode and 15)
        val second = input.readUnsignedByte()
        assertTrue("client frame must be masked", second and 128 != 0)
        var length = second and 127
        if (length == 126) length = input.readUnsignedShort()
        require(length < 65536)
        val mask = ByteArray(4); input.readFully(mask)
        val bytes = ByteArray(length); input.readFully(bytes)
        bytes.indices.forEach { bytes[it] = (bytes[it].toInt() xor mask[it % 4].toInt()).toByte() }
        return bytes
    }

    @Test fun connectsAndPublishesQosOneOverDirectWss() {
        val original = SSLContext.getDefault()
        SSLContext.setDefault(context(false, true))
        val executor = Executors.newSingleThreadExecutor()
        try {
            (context(true, true).serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { server ->
                server.soTimeout = 8000
                val exchange = executor.submit<Boolean> {
                    (server.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 8000
                        val input = DataInputStream(socket.inputStream)
                        val out = socket.outputStream
                        val bytes = ByteArrayOutputStream()
                        while (!bytes.toString("US-ASCII").endsWith("\r\n\r\n")) { val b = input.read(); if (b < 0) error("EOF"); bytes.write(b); require(bytes.size() < 16384) }
                        val request = bytes.toString("US-ASCII")
                        assertTrue(request.startsWith("GET /mqtt HTTP/1.1\r\n"))
                        assertTrue(request.contains("Sec-WebSocket-Protocol: mqtt\r\n", true))
                        val key = request.lines().first { it.startsWith("Sec-WebSocket-Key:", true) }.substringAfter(':').trim()
                        val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
                        out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Protocol: mqtt\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray()); out.flush()
                        assertEquals(0x10, frame(input)[0].toInt() and 0xff)
                        out.write(byteArrayOf(0x82.toByte(), 4, 0x20, 2, 0, 0)); out.flush()
                        val publish = frame(input)
                        assertEquals(0x32, publish[0].toInt() and 0xff) // QoS 1, not retained
                        var i = 1
                        while (publish[i++].toInt() and 0x80 != 0) { }
                        val topicLen = (publish[i++].toInt() and 255) * 256 + (publish[i++].toInt() and 255)
                        val topic = String(publish, i, topicLen, Charsets.UTF_8); i += topicLen
                        assertEquals("test/car.basic.vehicle_speed", topic)
                        out.write(byteArrayOf(0x82.toByte(), 4, 0x40, 2, publish[i], publish[i+1])); out.flush()
                        Thread.sleep(500)
                        true
                    }
                }
                val connected = CountDownLatch(1); val published = CountDownLatch(1); val failure = AtomicReference<String>()
                val publisher = MqttPublisher(folder.newFolder(), GatewayConfig(true, false, "wss://localhost:${server.localPort}/mqtt", "", "test"), MqttCredentials.from("", null), object : MqttPublisher.Listener {
                    override fun onConnected(reconnecting: Boolean) { connected.countDown() }
                    override fun onDisconnected(reason: String) { failure.set(reason); connected.countDown() }
                    override fun onPublishComplete(envelope: TelemetryEnvelope, success: Boolean, reason: String?) { if (!success) failure.set(reason); published.countDown() }
                })
                try {
                    publisher.connect()
                    val completed = connected.await(8, TimeUnit.SECONDS)
                    assertTrue("no callback; endpoint=" + (if (exchange.isDone) runCatching { exchange.get() }.toString() else "pending"), completed)
                    assertNull(failure.get()); assertTrue(publisher.isConnected())
                    publisher.publish(TelemetryEnvelope("test", "car.basic.vehicle_speed", "example", Instant.now(), 1, 0))
                    val delivered = published.await(8, TimeUnit.SECONDS)
                    assertTrue("no PUBACK; endpoint=" + (if (exchange.isDone) runCatching { exchange.get() }.toString() else "pending") + "; failure=" + failure.get(), delivered)
                    assertNull(failure.get()); assertTrue(exchange.get(8, TimeUnit.SECONDS))
                } finally { val done = CountDownLatch(1); publisher.disconnect { done.countDown() }; done.await(8, TimeUnit.SECONDS) }
            }
        } finally { executor.shutdownNow(); SSLContext.setDefault(original) }
    }

    @Test fun stalledWebSocketUpgradeClosesBeforeLeaseTransfer() {
        val original = SSLContext.getDefault()
        SSLContext.setDefault(context(false, true))
        val executor = Executors.newSingleThreadExecutor()
        try {
            (context(true, true).serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { server ->
                server.soTimeout = 8000
                val requestReceived = CountDownLatch(1)
                val socketClosed = CountDownLatch(1)
                val release = CountDownLatch(1)
                val exchange = executor.submit {
                    (server.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 20000
                        val input = socket.inputStream
                        val request = ByteArrayOutputStream()
                        try {
                            while (!request.toString("US-ASCII").endsWith("\r\n\r\n")) {
                                val b = input.read(); if (b < 0) return@submit
                                request.write(b); require(request.size() < 16384)
                            }
                            requestReceived.countDown()
                            if (input.read() == -1) socketClosed.countDown()
                        } catch (_: java.net.SocketException) { socketClosed.countDown() }
                        finally { release.await(1, TimeUnit.SECONDS) }
                    }
                    (server.accept() as SSLSocket).use { socket ->
                        socket.soTimeout = 8000
                        val input = DataInputStream(socket.inputStream)
                        val request = ByteArrayOutputStream()
                        while (!request.toString("US-ASCII").endsWith("\r\n\r\n")) {
                            val b = input.read(); if (b < 0) error("EOF during replacement upgrade")
                            request.write(b); require(request.size() < 16384)
                        }
                        val key = request.toString("US-ASCII").lines().first { it.startsWith("Sec-WebSocket-Key:", true) }.substringAfter(':').trim()
                        val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
                        socket.outputStream.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Protocol: mqtt\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
                        socket.outputStream.flush()
                        assertEquals(0x10, frame(input)[0].toInt() and 0xff)
                        socket.outputStream.write(byteArrayOf(0x82.toByte(), 4, 0x20, 2, 0, 0)); socket.outputStream.flush()
                        release.await(8, TimeUnit.SECONDS)
                    }
                }
                val persistence = folder.newFolder()
                val config = GatewayConfig(true, false, "wss://localhost:${server.localPort}/mqtt", "", "test")
                val replacementConnected = CountDownLatch(1)
                val listener = object : MqttPublisher.Listener {
                    override fun onConnected(reconnecting: Boolean) { replacementConnected.countDown() }
                    override fun onDisconnected(reason: String) = Unit
                    override fun onPublishComplete(envelope: TelemetryEnvelope, success: Boolean, reason: String?) = Unit
                }
                val lease = MqttPublisherLease<MqttPublisher> { publisher, completed -> publisher.disconnect(completed) }
                val oldOwner = Any(); val nextOwner = Any()
                val old = MqttPublisher(persistence, config, MqttCredentials.from("", null), listener)
                val done = CountDownLatch(1); val available = CountDownLatch(1)
                val result = AtomicReference<Boolean>()
                try {
                    assertSame(old, lease.acquire(oldOwner) { old })
                    old.connect()
                    assertTrue("HTTP upgrade request not received", requestReceived.await(8, TimeUnit.SECONDS))
                    lease.release(oldOwner) { result.set(it); done.countDown() }
                    assertNull(lease.acquire(nextOwner, { fail("replacement before close"); old }) { available.countDown() })
                    assertTrue("shutdown blocked by stalled WebSocket upgrade", done.await(6, TimeUnit.SECONDS))
                    assertEquals(true, result.get())
                    assertTrue("TLS socket remained open", socketClosed.await(3, TimeUnit.SECONDS))
                    assertTrue("lease not released", available.await(3, TimeUnit.SECONDS))
                    val client = MqttPublisher::class.java.getDeclaredField("client").apply { isAccessible = true }.get(old) as org.eclipse.paho.client.mqttv3.MqttAsyncClient
                    val comms = org.eclipse.paho.client.mqttv3.MqttAsyncClient::class.java.getDeclaredField("comms").apply { isAccessible = true }.get(client) as org.eclipse.paho.client.mqttv3.internal.ClientComms
                    assertTrue("old Paho client not closed", comms.isClosed)
                    val replacement = lease.acquire(nextOwner) { MqttPublisher(persistence, config, MqttCredentials.from("", null), listener) }
                    assertNotNull(replacement)
                    replacement!!.connect()
                    assertTrue("replacement did not reconnect", replacementConnected.await(8, TimeUnit.SECONDS))
                    val closed = CountDownLatch(1)
                    val replacementResult = AtomicReference<Boolean>()
                    lease.release(nextOwner) { replacementResult.set(it); closed.countDown() }
                    assertTrue(closed.await(6, TimeUnit.SECONDS))
                    assertEquals(true, replacementResult.get())
                } finally { release.countDown(); server.close(); exchange.cancel(true) }
            }
        } finally { executor.shutdownNow(); SSLContext.setDefault(original) }
    }

    @Test fun stalledTlsHandshakeIsCancelled() {
        java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val hello = CountDownLatch(1); val socketClosed = CountDownLatch(1)
            val broker = Thread {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 10000
                        if (socket.getInputStream().read() >= 0) hello.countDown()
                        while (socket.getInputStream().read() >= 0) { }
                        socketClosed.countDown()
                    }
                } catch (_: java.net.SocketException) { socketClosed.countDown() }
            }.apply { isDaemon = true; start() }
            val publisher = MqttPublisher(folder.newFolder(), GatewayConfig(true, false, "wss://localhost:${server.localPort}/mqtt", "", "test"), MqttCredentials.from("", null), object : MqttPublisher.Listener {
                override fun onConnected(reconnecting: Boolean) = fail("connected despite stalled TLS")
                override fun onDisconnected(reason: String) = Unit
                override fun onPublishComplete(envelope: TelemetryEnvelope, success: Boolean, reason: String?) = Unit
            })
            try {
                publisher.connect()
                assertTrue("no TLS ClientHello", hello.await(6, TimeUnit.SECONDS))
                val done = CountDownLatch(1); val result = AtomicReference<Boolean>()
                publisher.disconnect { result.set(it); done.countDown() }
                assertTrue("TLS shutdown stalled", done.await(6, TimeUnit.SECONDS))
                assertEquals(true, result.get())
                assertTrue("TLS socket stayed open", socketClosed.await(3, TimeUnit.SECONDS))
            } finally { server.close(); broker.join(6000) }
        }
    }

    @Test fun shutdownWaitsForInFlightFailureCallback() {
        val original = SSLContext.getDefault(); SSLContext.setDefault(context(false, true))
        val executor = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            (context(true, true).serverSocketFactory.createServerSocket(0, 2, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { server ->
                server.soTimeout = 5000
                val broker = executor.submit {
                    repeat(2) {
                        try { (server.accept() as SSLSocket).use { it.soTimeout = 4000; it.startHandshake() } }
                        catch (_: Exception) { }
                    }
                }
                val entered = CountDownLatch(1)
                val publisher = MqttPublisher(folder.newFolder(), GatewayConfig(true, false, "wss://127.0.0.1:${server.localPort}/mqtt", "", "test"), MqttCredentials.from("", null), object : MqttPublisher.Listener {
                    override fun onConnected(reconnecting: Boolean) = Unit
                    override fun onDisconnected(reason: String) { entered.countDown(); release.await(8, TimeUnit.SECONDS) }
                    override fun onPublishComplete(envelope: TelemetryEnvelope, success: Boolean, reason: String?) = Unit
                })
                try {
                    publisher.connect()
                    assertTrue("failure callback not entered", entered.await(8, TimeUnit.SECONDS))
                    val done = CountDownLatch(1); val result = AtomicReference<Boolean>()
                    publisher.disconnect { result.set(it); done.countDown() }
                    assertFalse("shutdown completed while the old callback was running", done.await(1, TimeUnit.SECONDS))
                    release.countDown()
                    assertTrue("shutdown did not finish after callback returned", done.await(8, TimeUnit.SECONDS))
                    assertEquals(true, result.get())
                } finally { release.countDown(); server.close(); broker.cancel(true) }
            }
        } finally { executor.shutdownNow(); SSLContext.setDefault(original) }
    }

    @Test fun wssRejectsTrustedCertificateForWrongHostname() { rejectsTls(host = "127.0.0.1", trust = true) }
    @Test fun wssRejectsUntrustedCertificate() { rejectsTls(host = "localhost", trust = false) }

    private fun rejectsTls(host: String, trust: Boolean) {
        val original = SSLContext.getDefault(); SSLContext.setDefault(context(false, trust))
        val executor = Executors.newSingleThreadExecutor()
        try {
            (context(true, true).serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { server ->
                server.soTimeout = 8000
                val received = executor.submit<Boolean> {
                    var leaked = false
                    repeat(2) {
                        try { (server.accept() as SSLSocket).use { it.soTimeout = 8000; it.startHandshake(); leaked = leaked || it.inputStream.read() >= 0 } }
                        catch (_: Exception) { }
                    }
                    leaked
                }
                val done = CountDownLatch(1); val connected = AtomicReference(false)
                val publisher = MqttPublisher(folder.newFolder(), GatewayConfig(true, false, "wss://$host:${server.localPort}/mqtt", "", "test"), MqttCredentials.from("", null), object : MqttPublisher.Listener {
                    override fun onConnected(reconnecting: Boolean) { connected.set(true); done.countDown() }
                    override fun onDisconnected(reason: String) { done.countDown() }
                    override fun onPublishComplete(envelope: TelemetryEnvelope, success: Boolean, reason: String?) = Unit
                })
                try { publisher.connect(); assertTrue(done.await(8, TimeUnit.SECONDS)); assertFalse(connected.get()); assertFalse(received.get(8, TimeUnit.SECONDS)) }
                finally { val closed = CountDownLatch(1); publisher.disconnect { closed.countDown() }; closed.await(8, TimeUnit.SECONDS) }
            }
        } finally { executor.shutdownNow(); SSLContext.setDefault(original) }
    }
}
