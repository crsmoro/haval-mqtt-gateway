package com.crsmoro.havalmqttgateway

import android.content.Context

import java.util.concurrent.atomic.AtomicLong
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.persist.MqttDefaultFilePersistence
import org.eclipse.paho.client.mqttv3.MqttMessage
import java.io.File
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean

internal class MqttPublisher @JvmOverloads constructor(
    persistenceDir: File,
    private val config: GatewayConfig,
    private val credentials: MqttCredentials,
    private val listener: Listener,
    private val discoveryAllowed: () -> Boolean = { true }
) {
    constructor(context: Context, config: GatewayConfig, credentials: MqttCredentials, listener: Listener, discoveryAllowed: () -> Boolean = { true }) :
        this(context.applicationContext.getDir("mqtt-persistence", Context.MODE_PRIVATE), config, credentials, listener, discoveryAllowed)
    interface Listener {
        fun onHomeAssistantBirth() {}
        fun onConnected(reconnecting: Boolean)
        fun onDisconnected(reason: String)
        fun onPublishComplete(envelope: TelemetryEnvelope, success: Boolean, reason: String? = null)
    }

    private val client: MqttAsyncClient
    private val connecting = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val listenerLock = Object()
    private var activeListeners = 0
    @Volatile private var connectToken: org.eclipse.paho.client.mqttv3.IMqttToken? = null
    @Volatile private var wssFactory: CancellableSslSocketFactory? = null
    private val disconnectLock = Any()
    private var disconnecting = false
    private var disconnectConfirmed = false
    private val disconnectCallbacks = mutableListOf<(Boolean) -> Unit>()
    private val discoveryGeneration = AtomicLong()
    private val discoveryDispatchLock = Any()
    private val subscriptionGeneration = AtomicLong()
    private val subscriptionRetry = AtomicReference<ScheduledFuture<*>?>()
    private val subscriptionLock = Any()

    init {
        client = MqttAsyncClient(
            config.brokerUri,
            if (config.clientInstanceId.isNotBlank()) MqttClientIdBuilder.fromInstallation(config.topicPrefix, config.clientInstanceId)
            else MqttClientIdBuilder.fromTopicPrefix(config.topicPrefix),
            MqttDefaultFilePersistence(persistenceDir.absolutePath)
        )
        client.setCallback(object : MqttCallbackExtended {
            override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                connecting.set(false)
                if (stopped.get()) {
                    disconnect()
                    return
                }
                synchronized(discoveryDispatchLock) { discoveryGeneration.incrementAndGet() }
                val subscriptionEpoch = synchronized(subscriptionLock) {
                    subscriptionRetry.getAndSet(null)?.cancel(false)
                    subscriptionGeneration.incrementAndGet()
                }
                if (config.publishHomeAssistant) {
                    subscribeToStatus(subscriptionEpoch, 0)
                }
                notifyListener { listener.onConnected(reconnect) }
            }

            override fun connectionLost(cause: Throwable?) {
                connecting.set(false)
                if (stopped.get()) {
                    disconnect()
                    return
                }
                synchronized(discoveryDispatchLock) { discoveryGeneration.incrementAndGet() }
                synchronized(subscriptionLock) {
                    subscriptionGeneration.incrementAndGet()
                    subscriptionRetry.getAndSet(null)?.cancel(false)
                }
                notifyListener { listener.onDisconnected(cause?.message ?: "Conexão perdida") }
            }

            override fun messageArrived(topic: String?, message: MqttMessage?) {
                if (config.publishHomeAssistant && discoveryAllowed() && topic == "homeassistant/status" &&
                    message?.payload?.toString(Charsets.UTF_8) == "online") {
                    synchronized(discoveryDispatchLock) { discoveryGeneration.incrementAndGet() }
                    notifyListener { listener.onHomeAssistantBirth() }
                }
            }

            override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
        })
    }

    private fun subscribeToStatus(epoch: Long, attempt: Int) {
        if (epoch != subscriptionGeneration.get() || !client.isConnected || !discoveryAllowed()) return
        fun retry() {
            synchronized(subscriptionLock) {
                if (attempt + 1 >= STATUS_SUBSCRIBE_MAX_ATTEMPTS || epoch != subscriptionGeneration.get()) return
                val delay = STATUS_SUBSCRIBE_INITIAL_DELAY_MS shl attempt
                val scheduled = subscriptionRetries.schedule({ subscribeToStatus(epoch, attempt + 1) }, delay, TimeUnit.MILLISECONDS)
                subscriptionRetry.getAndSet(scheduled)?.cancel(false)
            }
        }
        try {
            client.subscribe("homeassistant/status", 1, null, object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: org.eclipse.paho.client.mqttv3.IMqttToken?) {
                    val granted = asyncActionToken?.grantedQos
                    if (granted == null || granted.size != 1 || granted[0] !in 0..1) retry()
                }
                override fun onFailure(asyncActionToken: org.eclipse.paho.client.mqttv3.IMqttToken?, exception: Throwable?) = retry()
            })
        } catch (_: Throwable) { retry() }
    }

    @Synchronized fun connect() {
        if (stopped.get()) return
        if (client.isConnected) {
            notifyListener { listener.onConnected(reconnecting = false) }
            return
        }
        if (!connecting.compareAndSet(false, true)) return
        val options = MqttConnectOptions().apply {
            isAutomaticReconnect = false
            // Application queues and discovery replay handle retries. A persistent Paho
            // session could otherwise resend an unacknowledged deletion after opt-out.
            isCleanSession = true
            keepAliveInterval = KEEP_ALIVE_SECONDS
            connectionTimeout = CONNECT_TIMEOUT_SECONDS
            if (config.brokerUri.startsWith("wss://")) {
                // Use the platform trust store and retain HTTPS endpoint identification.
                socketFactory = CancellableSslSocketFactory(javax.net.ssl.SSLContext.getDefault().socketFactory)
                    .also { wssFactory = it }
                isHttpsHostnameVerificationEnabled = true
            }
            if (credentials.username.isNotBlank()) userName = credentials.username
            if (!credentials.password.isNullOrEmpty()) {
                password = credentials.password.toCharArray()
            }
        }
        try {
            connectToken = client.connect(options, null, object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: org.eclipse.paho.client.mqttv3.IMqttToken?) {
                    // If shutdown began during CONNECT, complete cleanup after Paho reports
                    // the late action; process ownership remains leased until close is proven.
                    if (stopped.get()) disconnect()
                }
                override fun onFailure(
                    asyncActionToken: org.eclipse.paho.client.mqttv3.IMqttToken?,
                    exception: Throwable?
                ) {
                    connecting.set(false)
                    if (stopped.get()) disconnect()
                    else notifyListener { listener.onDisconnected(exception?.message ?: "Falha ao conectar") }
                }
            })
        } catch (t: Throwable) {
            connecting.set(false)
            notifyListener { listener.onDisconnected(t.message ?: "Falha ao iniciar conexão") }
        }
    }

    fun isConnected(): Boolean = client.isConnected

    fun publish(envelope: TelemetryEnvelope, propertyAllowed: () -> Boolean = { true }) {
        val topic = MqttTopicBuilder.build(envelope.topicPrefix, envelope.key)
        if (topic == null) {
            notifyListener { listener.onPublishComplete(envelope, success = false, reason = "Tópico inválido") }
            return
        }
        val messages = buildList {
            add(topic to envelope.toJson())
            if (envelope.key == GpsLocationContract.KEY) {
                add(GpsLocationContract.attributesTopic(topic) to envelope.rawValue)
            }
        }
        publishNext(envelope, messages, 0, AtomicBoolean(false), propertyAllowed)
    }

    private fun publishNext(
        envelope: TelemetryEnvelope,
        messages: List<Pair<String, String>>,
        index: Int,
        completed: AtomicBoolean,
        propertyAllowed: () -> Boolean
    ) {
        if (completed.get()) return
        if (!client.isConnected) {
            completePublish(envelope, completed, false, "MQTT desconectado")
            return
        }
        val (topic, payload) = messages[index]
        val message = MqttMessage(payload.toByteArray(Charsets.UTF_8)).apply {
            qos = QOS_AT_LEAST_ONCE
            isRetained = false
        }
        val allowed = DiscoveryDispatchGate.dispatch(propertyAllowed) {
          MqttPublishGuard.execute(
            publish = {
                client.publish(topic, message, "${envelope.key}:$index", object : IMqttActionListener {
                    override fun onSuccess(asyncActionToken: org.eclipse.paho.client.mqttv3.IMqttToken?) {
                        if (index + 1 < messages.size) publishNext(envelope, messages, index + 1, completed, propertyAllowed)
                        else completePublish(envelope, completed, true, null)
                    }

                    override fun onFailure(
                        asyncActionToken: org.eclipse.paho.client.mqttv3.IMqttToken?,
                        exception: Throwable?
                    ) = completePublish(envelope, completed, false, exception?.message ?: "Falha ao publicar")
                })
            },
            onFailure = { error ->
                completePublish(envelope, completed, false, error.message ?: "Falha síncrona ao publicar")
            }
          )
        }
        if (!allowed) completePublish(envelope, completed, true, null)
    }

    private fun completePublish(envelope: TelemetryEnvelope, completed: AtomicBoolean, success: Boolean, reason: String?) {
        if (completed.compareAndSet(false, true)) {
            notifyListener { listener.onPublishComplete(envelope, success, reason) }
        }
    }

    fun publishDiscovery(message: HomeAssistantDiscovery.Message, onComplete: (Boolean) -> Unit) {
        publishDiscovery(message, { true }, onComplete)
    }

    fun publishDiscovery(message: HomeAssistantDiscovery.Message, propertyAllowed: () -> Boolean, onComplete: (Boolean) -> Unit) {
        val completed = AtomicBoolean(false)
        val timeout = AtomicReference<ScheduledFuture<*>?>()
        val generation = discoveryGeneration.get()
        fun complete(success: Boolean) {
            val first = synchronized(discoveryDispatchLock) { completed.compareAndSet(false, true) }
            if (first) {
                timeout.get()?.cancel(false)
                onComplete(success)
            }
        }
        // A discovery publication must never synthesize, overwrite, or delete
        // any other retained config, regardless of domain or transport.
        val messages = listOf(Triple(message.topic, message.payload, true))
        fun send(index: Int) {
            if (completed.get()) return
            val allowed = DiscoveryDispatchGate.dispatch({ discoveryAllowed() && propertyAllowed() }) {
                synchronized(discoveryDispatchLock) {
                    if (completed.get()) return@dispatch
                    if (generation != discoveryGeneration.get() || !client.isConnected) {
                        complete(false); return@dispatch
                    }
                    if (index == messages.size) { complete(true); return@dispatch }
                    val (topic, payload, retained) = messages[index]
                    try {
                        val mqttMessage = MqttMessage(payload.toByteArray(Charsets.UTF_8)).apply {
                            qos = QOS_AT_LEAST_ONCE
                            isRetained = retained
                        }
                        client.publish(topic, mqttMessage, null, object : IMqttActionListener {
                            override fun onSuccess(asyncActionToken: org.eclipse.paho.client.mqttv3.IMqttToken?) = send(index + 1)
                            override fun onFailure(asyncActionToken: org.eclipse.paho.client.mqttv3.IMqttToken?, exception: Throwable?) = complete(false)
                        })
                    } catch (_: Throwable) { complete(false) }
                }
            }
            if (!allowed) complete(false)
        }
        timeout.set(discoveryTimeouts.schedule({ complete(false) }, DISCOVERY_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        send(0)
    }

    @Synchronized fun disconnect(onComplete: (Boolean) -> Unit = {}) {
        synchronized(listenerLock) { stopped.set(true) }
        synchronized(discoveryDispatchLock) { discoveryGeneration.incrementAndGet() }
        synchronized(subscriptionLock) {
            subscriptionGeneration.incrementAndGet()
            subscriptionRetry.getAndSet(null)?.cancel(false)
        }
        val startWorker = synchronized(disconnectLock) {
            if (disconnectConfirmed) {
                false
            } else {
                disconnectCallbacks += onComplete
                if (disconnecting) false
                else {
                    disconnecting = true
                    true
                }
            }
        }
        if (!startWorker) {
            val alreadyClosed = synchronized(disconnectLock) { disconnectConfirmed }
            if (alreadyClosed) runCatching { onComplete(true) }
            return
        }

        Thread({
            var closed = false
            var listenerTimedOut = false
            val token = connectToken
            val wss = wssFactory
            val cancellable = wss != null
            try {
                // Close the WSS transport first where it is cancellable. For a normal
                // Paho CONNECT, wait for its action token: CLIENT_CLOSED can be reported
                // before the outstanding socket has actually left its CONNECT state.
                if (!client.isConnected && cancellable) {
                    wss?.shutdown()

                }
                val connectDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                    CONNECT_TIMEOUT_SECONDS * 1_000L + DISCONNECT_TIMEOUT_MS
                )
                var interrupted = false
                while (token != null && !token.isComplete && System.nanoTime() < connectDeadline) {
                    if (cancellable && !connecting.get() && closeIfPahoDisconnected()) {
                        closed = true
                        break
                    }
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(connectDeadline - System.nanoTime()).coerceAtLeast(1L)
                    try { token.waitForCompletion(minOf(250L, remainingMs)) }
                    catch (_: org.eclipse.paho.client.mqttv3.MqttException) { }
                    if (!token.isComplete) {
                        try { Thread.sleep(25) } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            interrupted = true
                            break
                        }
                    }
                }
                while (!closed && token?.isComplete == true && connecting.get() && System.nanoTime() < connectDeadline) {
                    try { Thread.sleep(25) } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        interrupted = true
                        break
                    }
                }
                val connectSettled = !interrupted && (token == null || token.isComplete) && !connecting.get()
                if (!connectSettled && cancellable) {
                    // Paho can settle its state just after the action token's bounded wait.
                    // Give the cancelled transport one last bounded chance to close internally.
                    val closeDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DISCONNECT_TIMEOUT_MS)
                    while (!closed && System.nanoTime() < closeDeadline) {
                        closed = !connecting.get() && closeIfPahoDisconnected()
                        if (!closed) {
                            try { Thread.sleep(25) } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                break
                            }
                        }
                    }
                }
                if (connectSettled || closed || cancellable) {
                    if (client.isConnected) {
                        val disconnectToken = runCatching { client.disconnect(DISCONNECT_TIMEOUT_MS) }.getOrNull()
                        if (disconnectToken != null) runCatching { disconnectToken.waitForCompletion(DISCONNECT_TIMEOUT_MS) }
                    }
                    wss?.shutdown()
                    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DISCONNECT_TIMEOUT_MS)
                    while (true) {
                        try {
                            // Paho 1.2.5 close() during DISCONNECTING silently sets
                            // closePending; that can also prevent shutdownConnection.
                            // Probe via public disconnect(), but only after CONNECT has settled.
                            client.disconnect(1)
                        } catch (e: org.eclipse.paho.client.mqttv3.MqttException) {
                            when (e.reasonCode) {
                                org.eclipse.paho.client.mqttv3.MqttException.REASON_CODE_CLIENT_CLOSED.toInt() -> {
                                    closed = true
                                    break
                                }
                                org.eclipse.paho.client.mqttv3.MqttException.REASON_CODE_CLIENT_ALREADY_DISCONNECTED.toInt() -> {
                                    // Only attempt close after disconnect processing finished;
                                    // a subsequent probe must still confirm CLIENT_CLOSED.
                                    try { client.close() } catch (_: org.eclipse.paho.client.mqttv3.MqttException) { }
                                }
                                org.eclipse.paho.client.mqttv3.MqttException.REASON_CODE_CONNECT_IN_PROGRESS.toInt(),
                                org.eclipse.paho.client.mqttv3.MqttException.REASON_CODE_CLIENT_CONNECTED.toInt(),
                                org.eclipse.paho.client.mqttv3.MqttException.REASON_CODE_CLIENT_DISCONNECTING.toInt() -> Unit
                                else -> try { client.close() } catch (_: org.eclipse.paho.client.mqttv3.MqttException) { break }
                            }
                        }
                        if (System.nanoTime() >= deadline) break
                        try { Thread.sleep(25) } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                }
                // Paho resolves DNS before createSocket(); cancellation cannot stop
                // that resolver. Retain the lease until CONNECT's callback settles.
                if (connecting.get()) closed = false
                if (closed) {
                    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DISCONNECT_TIMEOUT_MS)
                    synchronized(listenerLock) {
                        while (activeListeners != 0) {
                            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                            if (remaining <= 0) { closed = false; listenerTimedOut = true; break }
                            listenerLock.wait(remaining)
                        }
                    }
                }
            } catch (_: Throwable) {
                closed = false
            } finally {
                runCatching { wss?.shutdown() }
                val callbacks = synchronized(disconnectLock) {
                    disconnecting = false
                    if (closed) {
                        disconnectConfirmed = true
                        disconnectCallbacks.toList().also { disconnectCallbacks.clear() }
                    } else {
                        // Keep callbacks registered: the late CONNECT action can invoke
                        // disconnect again, and its confirmed close must release the lease.
                        disconnectCallbacks.toList()
                    }
                }
                if (!closed) runCatching { listener.onDisconnected("Falha ao encerrar MQTT") }
                callbacks.forEach { callback -> runCatching { callback(closed) } }
                // If the last listener finished between the timeout and the worker
                // releasing disconnecting, its own retry joined this worker. Retry now.
                if (listenerTimedOut && synchronized(listenerLock) { activeListeners == 0 }) disconnect()
            }
        }, "MqttGatewayDisconnect").apply {
            isDaemon = true
            start()
        }
    }

    private fun notifyListener(action: () -> Unit) {
        synchronized(listenerLock) {
            if (stopped.get()) return
            activeListeners++
        }
        try { action() } finally {
            synchronized(listenerLock) {
                activeListeners--
                listenerLock.notifyAll()
            }
            if (stopped.get()) disconnect()
        }
    }

    private fun closeIfPahoDisconnected(): Boolean {
        try {
            client.disconnect(1)
            return false
        } catch (e: org.eclipse.paho.client.mqttv3.MqttException) {
            return when (e.reasonCode) {
                org.eclipse.paho.client.mqttv3.MqttException.REASON_CODE_CLIENT_CLOSED.toInt() -> true
                org.eclipse.paho.client.mqttv3.MqttException.REASON_CODE_CLIENT_ALREADY_DISCONNECTED.toInt() -> {
                    try { client.close() } catch (_: org.eclipse.paho.client.mqttv3.MqttException) { return false }
                    try {
                        client.disconnect(1)
                        false
                    } catch (closed: org.eclipse.paho.client.mqttv3.MqttException) {
                        closed.reasonCode == org.eclipse.paho.client.mqttv3.MqttException.REASON_CODE_CLIENT_CLOSED.toInt()
                    }
                }
                else -> false
            }
        }
    }

    companion object {
        private val discoveryTimeouts = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "MqttDiscoveryTimeout").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private val subscriptionRetries = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "MqttStatusSubscribeRetry").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private const val STATUS_SUBSCRIBE_MAX_ATTEMPTS = 5
        private const val STATUS_SUBSCRIBE_INITIAL_DELAY_MS = 1_000L
        private const val DISCOVERY_TIMEOUT_SECONDS = 10L
        private const val KEEP_ALIVE_SECONDS = 30
        private const val CONNECT_TIMEOUT_SECONDS = 10
        private const val DISCONNECT_TIMEOUT_MS = 2_000L
        private const val QOS_AT_LEAST_ONCE = 1
    }
}
