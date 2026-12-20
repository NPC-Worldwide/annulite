package com.annulite.ring

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class AnnuliteEventBusTest {
    @Test
    fun `non-suspending publisher does not drop a history-sized burst`() = runBlocking {
        val eventCount = 1_000
        val collected = async(start = CoroutineStart.UNDISPATCHED) {
            AnnuliteEventBus.events
                .filterIsInstance<AnnuliteEvent.FirmwareVersion>()
                .take(eventCount)
                .toList()
        }

        repeat(eventCount) { AnnuliteEventBus.publishBlocking(AnnuliteEvent.FirmwareVersion(it)) }

        assertEquals(eventCount, withTimeout(2_000) { collected.await() }.size)
    }

    /**
     * Issue #60: the spot-measurement gate rides the bus *because* delivery keeps publish order.
     * The coordinator sends close → (ring samples) → open → settled reading, and the persistence
     * collector must see them in exactly that order however far behind the ring it runs. If this
     * ever fails, the gate silently lets queued samples through again.
     */
    @Test
    fun `non-suspending publishes are delivered in publish order`() = runBlocking {
        val now = java.time.Instant.now()
        val sent = listOf(
            AnnuliteEvent.LiveSampleGate(MeasurementKind.HEART_RATE, closed = true),
            AnnuliteEvent.HeartRateSample(47, now),
            AnnuliteEvent.HeartRateSample(46, now),
            AnnuliteEvent.HeartRateSample(81, now),
            AnnuliteEvent.LiveSampleGate(MeasurementKind.HEART_RATE, closed = false),
            AnnuliteEvent.HeartRateSample(81, now, spot = true),
        )
        val collected = async(start = CoroutineStart.UNDISPATCHED) {
            AnnuliteEventBus.events
                .filter { it is AnnuliteEvent.LiveSampleGate || it is AnnuliteEvent.HeartRateSample }
                .take(sent.size)
                .toList()
        }

        sent.forEach { AnnuliteEventBus.publishBlocking(it) }

        assertEquals(sent, withTimeout(2_000) { collected.await() })
    }
}
