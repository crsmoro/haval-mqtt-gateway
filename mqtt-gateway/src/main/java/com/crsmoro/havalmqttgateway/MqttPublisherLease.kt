package com.crsmoro.havalmqttgateway

/** Process-wide publisher ownership; uncertainty never grants another client a lease. */
internal class MqttPublisherLease<T : Any>(private val close: (T, (Boolean) -> Unit) -> Unit) {
    private val lock = Any()
    private var entry: Entry<T>? = null
    private val waiters = mutableListOf<Waiter>()

    private class Entry<T>(val owner: Any, var value: T?) {
        var closing = false
        var closeFailed = false
        var closeAttempt: CloseAttempt? = null
        val completions = mutableListOf<(Boolean) -> Unit>()
    }
    private class CloseAttempt {
        var failureReported = false
        var terminal = false
        val completions = mutableListOf<(Boolean) -> Unit>()
    }
    private class Waiter(val owner: Any, var onAvailable: () -> Unit)

    fun acquire(owner: Any, create: () -> T): T? = acquire(owner, create, null)

    fun acquire(owner: Any, create: () -> T, onAvailable: (() -> Unit)?): T? = synchronized(lock) {
        val current = entry
        if (current == null) {
            val reserved = Entry<T>(owner, null)
            entry = reserved
            // Factory construction must not start network I/O. If it throws, no
            // connected client was published and this empty reservation is safe to drop.
            try {
                return@synchronized create().also { reserved.value = it }
            } catch (failure: Throwable) {
                if (entry === reserved && reserved.value == null) entry = null
                throw failure
            }
        }
        if (current.owner === owner && !current.closing && !current.closeFailed) return@synchronized current.value
        if (onAvailable != null) {
            val waiter = waiters.firstOrNull { it.owner === owner }
            if (waiter == null) waiters += Waiter(owner, onAvailable)
            else waiter.onAvailable = onAvailable
        }
        null
    }

    fun cancelWait(owner: Any) = synchronized(lock) {
        waiters.removeAll { it.owner === owner }
        Unit
    }

    /** A live waiter may retry closing an orphaned publisher, but never replace it directly. */
    fun retryClose(owner: Any): Boolean {
        val currentOwner = synchronized(lock) {
            val current = entry ?: return@synchronized null
            if (current.closing || current.value == null || waiters.none { it.owner === owner }) null
            else current.owner
        } ?: return false
        release(currentOwner)
        return true
    }

    fun release(owner: Any, completed: (Boolean) -> Unit = {}) {
        var rejected = false
        var attempt: CloseAttempt? = null
        val reserved = synchronized(lock) {
            val current = entry
            if (current == null || current.owner !== owner) {
                rejected = true
                null
            } else if (current.closing) {
                current.completions += completed
                null
            } else if (current.value == null) {
                rejected = true
                null
            } else {
                current.closing = true
                current.completions += completed
                CloseAttempt().also {
                    attempt = it
                    current.closeAttempt = it
                }
                current
            }
        }
        if (rejected) {
            completed(false)
            return
        }
        if (reserved == null) return
        val thisAttempt = attempt!!

        val finish: (Boolean) -> Unit = { closed ->
            var callbacks = emptyList<(Boolean) -> Unit>()
            var available = emptyList<() -> Unit>()
            var acceptedSuccess = false
            synchronized(lock) {
                if (entry === reserved && reserved.closeAttempt === thisAttempt && !thisAttempt.terminal) {
                    if (closed) {
                        thisAttempt.terminal = true
                        acceptedSuccess = true
                        callbacks = (reserved.completions + thisAttempt.completions).toList()
                        reserved.completions.clear()
                        thisAttempt.completions.clear()
                    } else if (!thisAttempt.failureReported) {
                        thisAttempt.failureReported = true
                        reserved.closing = false
                        reserved.closeFailed = true
                        thisAttempt.completions += reserved.completions
                        callbacks = reserved.completions.toList()
                        reserved.completions.clear()
                    }
                }
            }
            callbacks.forEach { callback -> runCatching { callback(closed) } }
            if (acceptedSuccess) {
                // Keep ownership reserved until every completion already queued (or
                // added while a completion runs) has returned. Never hold the lock
                // while invoking application code.
                while (true) {
                    val more = synchronized(lock) {
                        if (entry !== reserved || reserved.closeAttempt !== thisAttempt) return@synchronized null
                        if (reserved.completions.isNotEmpty()) {
                            reserved.completions.toList().also { reserved.completions.clear() }
                        } else {
                            reserved.closing = false
                            entry = null
                            available = waiters.map { it.onAvailable }
                            waiters.clear()
                            null
                        }
                    } ?: break
                    more.forEach { callback -> runCatching { callback(true) } }
                }
            }
            available.forEach { callback -> runCatching { callback() } }
        }
        try { close(reserved.value!!, finish) } catch (_: Throwable) { finish(false) }
    }
}

/** One lease per app process; every GatewayService instance must use this same owner registry. */
internal object MqttPublisherProcessLease {
    val lease = MqttPublisherLease<MqttPublisher> { publisher, completed ->
        publisher.disconnect(completed)
    }
}
