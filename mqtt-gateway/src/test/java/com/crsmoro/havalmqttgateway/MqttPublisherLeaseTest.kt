package com.crsmoro.havalmqttgateway

import org.junit.Assert.*
import org.junit.Test

class MqttPublisherLeaseTest {
    @Test fun replacementWaitsUntilCloseCompletionCallbacksReturn() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val available = java.util.concurrent.CountDownLatch(1)
        val callback = java.util.concurrent.atomic.AtomicReference<(Boolean) -> Unit>()
        val lease = MqttPublisherLease<Any> { _, done -> callback.set(done) }
        val owner = Any(); val next = Any()
        lease.acquire(owner) { Any() }
        lease.release(owner) { entered.countDown(); release.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        val thread = Thread { callback.get().invoke(true) }.apply { start() }
        try {
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertNull("replacement started while old completion callback was still running", lease.acquire(next, { Any() }) { available.countDown() })
            release.countDown()
            assertTrue(available.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertNotNull(lease.acquire(next) { Any() })
        } finally { release.countDown(); thread.join(5000) }
    }

    @Test fun staleSuccessCannotReleaseNewCloseAttemptAfterFailure() {
        val callbacks = mutableListOf<(Boolean) -> Unit>()
        val lease = MqttPublisherLease<Any> { _, cb -> callbacks.add(cb) }
        val first = Any(); val next = Any()
        assertNotNull(lease.acquire(first) { Any() })
        lease.release(first) { }
        callbacks[0](false) // timeout or failure, ownership remains
        assertNull(lease.acquire(next) { Any() })
        lease.release(first) { }
        callbacks[0](true) // duplicate from the old attempt
        assertNull("stale callback released an in-progress close", lease.acquire(next) { Any() })
        callbacks[1](true)
        assertNotNull(lease.acquire(next) { Any() })
    }

    @Test fun stopDuringReconfigurationKeepsRecreatedServiceBlockedUntilCloseConfirmed() {
        val closes = mutableListOf<(Boolean) -> Unit>()
        val lease = MqttPublisherLease<Any> { _, completed -> closes += completed }
        val originalService = Any()
        val recreatedService = Any()
        val oldPublisher = Any()
        var factoryCalls = 0
        var availableCallbacks = 0
        var oldCallbacks = 0

        assertSame(oldPublisher, lease.acquire(originalService) { oldPublisher })
        lease.release(originalService) { closed -> if (closed) oldCallbacks++ }
        // A stop racing reconfiguration must join the same outstanding close.
        lease.release(originalService) { closed -> if (closed) oldCallbacks++ }
        assertEquals("the close must not be started twice", 1, closes.size)
        assertNull("a recreated service must not collide with the old Paho client",
            lease.acquire(recreatedService, { factoryCalls++; Any() }) { availableCallbacks++ })
        assertEquals(0, factoryCalls)

        val completeClose = closes.single()
        completeClose(true)
        completeClose(false) // duplicate callback cannot undo success
        completeClose(true)
        assertEquals(2, oldCallbacks)
        assertEquals(1L, availableCallbacks.toLong())
        assertNotNull(lease.acquire(recreatedService) { factoryCalls++; Any() })
        assertEquals("recreating the service must not run its factory twice", 1, factoryCalls)
    }

    @Test fun failedCloseDoesNotReleaseOwnershipAndCanBeRetried() {
        val closes = mutableListOf<(Boolean) -> Unit>()
        val lease = MqttPublisherLease<Any> { _, completed -> closes += completed }
        val oldService = Any()
        val restartedService = Any()
        val oldPublisher = Any()
        var created = 0
        var available = 0

        assertSame(oldPublisher, lease.acquire(oldService) { oldPublisher })
        lease.release(oldService) { }
        assertNull(lease.acquire(restartedService, { created++; Any() }) { available++ })
        closes[0](false)
        assertNull("uncertain close must fail closed", lease.acquire(restartedService, { created++; Any() }) { available++ })
        assertEquals(0, available)
        assertEquals(0, created)

        lease.release(oldService) { }
        assertEquals("a retry should start a fresh close attempt", 2, closes.size)
        closes[0](true) // late duplicate from failed attempt must not free the newer close
        assertNull(lease.acquire(restartedService, { created++; Any() }) { available++ })
        assertEquals(0, available)
        closes[1](true)
        assertEquals(1, available)
        assertNotNull(lease.acquire(restartedService) { created++; Any() })
        assertEquals(1, created)
    }

    @Test fun lateConfirmedCloseCanReleaseLeaseAfterAnUncertainResult() {
        val closes = mutableListOf<(Boolean) -> Unit>()
        val lease = MqttPublisherLease<Any> { _, completed -> closes += completed }
        val oldService = Any()
        val restartedService = Any()
        var failed = 0
        var confirmed = 0
        var available = 0

        lease.acquire(oldService) { Any() }
        lease.release(oldService) { if (it) confirmed++ else failed++ }
        assertNull(lease.acquire(restartedService, { Any() }) { available++ })
        closes.single()(false)
        assertEquals(1, failed)
        assertEquals(0, available)

        closes.single()(true)
        assertEquals(1, confirmed)
        assertEquals(1, available)
        assertNotNull(lease.acquire(restartedService) { Any() })
    }

    @Test fun cancellingStoppedServiceWaiterPreventsStaleRestart() {
        val closes = mutableListOf<(Boolean) -> Unit>()
        val lease = MqttPublisherLease<Any> { _, completed -> closes += completed }
        val oldService = Any()
        val stoppedService = Any()
        val oldPublisher = Any()
        var staleCallbacks = 0

        lease.acquire(oldService) { oldPublisher }
        lease.release(oldService) { }
        assertNull(lease.acquire(stoppedService, { Any() }) { staleCallbacks++ })
        lease.cancelWait(stoppedService)
        closes.single()(true)
        assertEquals("a stopped/replaced service callback must not run", 0, staleCallbacks)
        assertNotNull(lease.acquire(Any()) { Any() })
    }

    @Test fun sameOwnerCannotReacquirePublisherAfterUncertainClose() {
        val closes = mutableListOf<(Boolean) -> Unit>()
        val lease = MqttPublisherLease<Any> { _, completed -> closes += completed }
        val owner = Any()
        var available = 0
        val oldPublisher = Any()
        assertSame(oldPublisher, lease.acquire(owner) { oldPublisher })
        lease.release(owner) { }
        closes.single()(false)

        assertNull("an uncertainly closed publisher must not be handed back to the same service",
            lease.acquire(owner, { Any() }) { available++ })
        assertTrue("the same waiting service must be allowed to retry the close", lease.retryClose(owner))
        assertEquals(2, closes.size)
        closes.last()(true)
        assertEquals(1, available)
        val replacement = Any()
        assertSame(replacement, lease.acquire(owner) { replacement })
    }

    @Test fun failedConstructionDoesNotStrandAnEmptyReservation() {
        val lease = MqttPublisherLease<Any> { _, _ -> fail("no publisher should need closing") }
        val firstOwner = Any()
        try {
            lease.acquire(firstOwner) { throw IllegalStateException("publisher creation failed") }
            fail("expected construction failure")
        } catch (expected: IllegalStateException) {
            assertEquals("publisher creation failed", expected.message)
        }
        val restartedOwner = Any()
        assertNotNull("a failed, unconnected construction must release its empty reservation",
            lease.acquire(restartedOwner) { Any() })
    }

    @Test fun recreatedWaiterCanRetryCloseAfterOriginalOwnerIsGone() {
        val closes = mutableListOf<(Boolean) -> Unit>()
        val lease = MqttPublisherLease<Any> { _, completed -> closes += completed }
        val originalService = Any()
        val recreatedService = Any()
        var available = 0
        assertNotNull(lease.acquire(originalService) { Any() })
        lease.release(originalService) { }
        assertNull(lease.acquire(recreatedService, { Any() }) { available++ })
        closes.single()(false)
        assertEquals(0, available)

        val retry = runCatching {
            lease.javaClass.getDeclaredMethod("retryClose", Any::class.java).apply { isAccessible = true }
        }.getOrNull()
        assertNotNull("a waiting service needs a safe way to retry the orphaned close", retry)
        assertEquals(true, retry!!.invoke(lease, recreatedService))
        assertEquals(2, closes.size)
        closes[0](true) // stale callback from the first attempt cannot release the newer close
        assertEquals(0, available)
        closes[1](true)
        assertEquals(1, available)
        assertNotNull(lease.acquire(recreatedService) { Any() })
    }
}
