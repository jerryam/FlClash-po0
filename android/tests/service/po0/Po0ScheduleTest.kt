package com.follow.clash.service.po0

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Po0ScheduleTest {
    private val settings = Po0Settings(interval = 5)
    private val exits = setOf("1.2.3.0/24")
    private val switchRetries = listOf(300L, 300L, 600L, 1_000L, 1_000L, 2_000L, 3_000L)

    private fun Po0Schedule.round(
        failed: Boolean = false,
        settled: Set<String>? = exits,
        config: Po0Settings = settings,
    ): Long? {
        startRound()
        finishRound(0, failed, settled, config, active = true)
        return dueAt
    }

    @Test
    fun `follows the interval and backs off after failures`() {
        val schedule = Po0Schedule()
        assertEquals(5_000L, schedule.round(settled = null))
        assertEquals(10_000L, schedule.round(failed = true, settled = null))
        assertEquals(20_000L, schedule.round(failed = true, settled = null))
        assertEquals(5_000L, schedule.round(settled = null))
    }

    @Test
    fun `slows down to a minute while the same exits stay listed`() {
        val schedule = Po0Schedule()
        assertEquals(
            listOf(5_000L, 5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L),
            List(7) { schedule.round() },
        )
    }

    @Test
    fun `a new exit, a network change, the screen or a manual run goes back to the interval`() {
        val schedule = Po0Schedule()
        repeat(5) { schedule.round() }
        assertEquals(5_000L, schedule.round(settled = setOf("5.6.7.0/24")))
        repeat(5) { schedule.round() }
        schedule.networkChanged()
        assertEquals(5_000L, schedule.round())
        repeat(5) { schedule.round() }
        schedule.manual()
        assertEquals(5_000L, schedule.round())
        repeat(5) { schedule.round() }
        schedule.screen(false)
        schedule.screen(true)
        assertEquals(5_000L, schedule.round())
    }

    @Test
    fun `keeps the interval when slowing down is off`() {
        val schedule = Po0Schedule()
        val fixed = settings.copy(adaptive = false)
        repeat(6) { assertEquals(5_000L, schedule.round(config = fixed)) }
    }

    @Test
    fun `with the screen off only a network change schedules rounds, retried at most twelve times`() {
        val schedule = Po0Schedule()
        assertFalse(schedule.screen(false))
        assertNull(schedule.round())
        schedule.networkChanged()
        schedule.kick(0, 1_000, debounce = true)
        assertEquals(1_000L, schedule.dueAt)
        assertEquals(
            switchRetries + listOf(10_000L, 20_000L, 30_000L, 30_000L, 30_000L, null),
            List(13) { schedule.round(failed = true, settled = null) },
        )
        schedule.networkChanged()
        assertNull(schedule.round())
        assertTrue(schedule.screen(true))
    }

    @Test
    fun `a round from before a network change leaves its retries pending`() {
        val schedule = Po0Schedule()
        schedule.screen(false)
        schedule.startRound()
        schedule.networkChanged()
        schedule.kick(0, 1_000, debounce = true)
        schedule.finishRound(0, failed = false, settled = exits, settings = settings, active = true)
        assertEquals(1_000L, schedule.dueAt)
        assertEquals(300L, schedule.round(failed = true, settled = null))
    }

    @Test
    fun `after a network change failures are retried at once with short timeouts until a round succeeds`() {
        val schedule = Po0Schedule()
        assertEquals(Po0Timeouts(5_000, 5_000), schedule.timeouts)
        assertFalse(schedule.afterSwitch)
        schedule.networkChanged()
        val timeouts = mutableListOf<Po0Timeouts>()
        val delays = List(9) {
            assertTrue(schedule.afterSwitch)
            timeouts += schedule.timeouts
            schedule.round(failed = true, settled = null)
        }
        assertEquals(switchRetries + listOf(10_000L, 20_000L), delays)
        assertEquals(listOf(1_000, 2_000, 3_000, 4_000) + List(5) { 5_000 }, timeouts.map { it.connectMs })
        assertEquals(listOf(2_000, 3_000, 4_000) + List(6) { 5_000 }, timeouts.map { it.answerMs })
        assertEquals(5_000L, schedule.round())
        assertEquals(Po0Timeouts(5_000, 5_000), schedule.timeouts)
        assertFalse(schedule.afterSwitch)
        assertEquals(10_000L, schedule.round(failed = true, settled = null))
    }

    @Test
    fun `a round cut short hands its manual run to the next one`() {
        val schedule = Po0Schedule()
        schedule.manual()
        schedule.startRound()
        assertFalse(schedule.manualPending)
        schedule.abandonRound()
        assertTrue(schedule.manualPending)
        schedule.round()
        schedule.abandonRound()
        assertFalse(schedule.manualPending)
    }

    @Test
    fun `a manual run stays busy through a round already under way`() {
        val schedule = Po0Schedule()
        schedule.startRound()
        schedule.manual()
        schedule.kick(0, 0)
        schedule.finishRound(0, failed = false, settled = exits, settings = settings, active = true)
        assertTrue(schedule.manualPending)
        assertEquals(0L, schedule.dueAt)
        schedule.round()
        assertFalse(schedule.manualPending)
    }

    @Test
    fun `a kick keeps the sooner round unless it debounces, and nothing runs while inactive`() {
        val schedule = Po0Schedule()
        schedule.kick(0, 5_000)
        schedule.kick(0, 1_000)
        assertEquals(1_000L, schedule.dueAt)
        schedule.kick(0, 3_000, debounce = true)
        assertEquals(3_000L, schedule.dueAt)
        schedule.startRound()
        schedule.finishRound(0, failed = false, settled = null, settings = settings, active = false)
        assertNull(schedule.dueAt)
    }

    @Test
    fun `reconnects once per network change, and again only for a token right behind`() {
        val reconnects = Po0Reconnects()
        assertFalse(reconnects.take(0, allowed = true))
        reconnects.listed()
        assertTrue(reconnects.take(0, allowed = true))
        assertFalse(reconnects.take(100, allowed = true))
        reconnects.listed()
        assertTrue(reconnects.take(2_000, allowed = true))
        reconnects.listed()
        assertFalse(reconnects.take(3_000, allowed = true))
        reconnects.networkChanged()
        assertFalse(reconnects.take(3_100, allowed = true))
        reconnects.listed()
        assertTrue(reconnects.take(20_000, allowed = true))
    }

    @Test
    fun `an exit listed while no reconnect is allowed asks for none later`() {
        val reconnects = Po0Reconnects()
        reconnects.listed()
        assertFalse(reconnects.take(0, allowed = false))
        assertFalse(reconnects.take(1, allowed = true))
    }
}
