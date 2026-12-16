package com.follow.clash.service.po0

/** When the next round runs. [Po0Firewall] holds its lock around every call. */
internal class Po0Schedule {
    var dueAt: Long? = null
        private set
    var manualPending = false
        private set
    var screenOn = true
        private set

    val timeouts: Po0Timeouts
        get() = if (pendingNetwork) po0SwitchTimeouts(failures) else Po0Timeouts()

    /** The network changed, and no round has got through for every token since. */
    val afterSwitch: Boolean
        get() = pendingNetwork

    private var failures = 0
    private var pendingNetwork = false
    private var roundManual = false
    private var screenOffRetries = 0
    private var networkGeneration = 0
    private var roundGeneration = 0
    private var steadyRounds = 0
    private var steadyState: Set<String>? = null

    fun cancel() {
        dueAt = null
    }

    fun kick(now: Long, delayMs: Long, debounce: Boolean = false) {
        val at = now + delayMs
        val current = dueAt
        dueAt = if (debounce || current == null) at else minOf(current, at)
    }

    /** Whether the screen turning on calls for a round now. */
    fun screen(on: Boolean): Boolean {
        if (screenOn == on) return false
        screenOn = on
        if (!on) {
            if (!pendingNetwork) dueAt = null
            return false
        }
        steadyRounds = 0
        return true
    }

    fun manual() {
        failures = 0
        steadyRounds = 0
        manualPending = true
    }

    fun settingsChanged() {
        failures = 0
        steadyRounds = 0
    }

    fun networkChanged() {
        failures = 0
        pendingNetwork = true
        screenOffRetries = 0
        steadyRounds = 0
        networkGeneration++
    }

    fun startRound() {
        dueAt = null
        roundManual = manualPending
        manualPending = false
        roundGeneration = networkGeneration
    }

    /** The round was cut short: a manual run it was serving is left to the next one. */
    fun abandonRound() {
        manualPending = manualPending || roundManual
        roundManual = false
    }

    /** [settled] is what [po0SettledState] made of the round. */
    fun finishRound(now: Long, failed: Boolean, settled: Set<String>?, settings: Po0Settings, active: Boolean) {
        val roundSawCurrentNetwork = roundGeneration == networkGeneration
        roundManual = false
        failures = if (failed) failures + 1 else 0
        if (!failed && roundSawCurrentNetwork) {
            pendingNetwork = false
            screenOffRetries = 0
        }
        val steady = roundSawCurrentNetwork && settled != null
        steadyRounds = when {
            !steady -> 0
            settled == steadyState -> steadyRounds + 1
            else -> 1
        }
        steadyState = settled.takeIf { steady }
        if (dueAt != null || !active) return
        val delay = when {
            failures > 0 && pendingNetwork -> po0SwitchRetryDelayMs(settings.interval, failures)
            failures == 0 && settings.adaptive -> po0RelaxedDelayMs(settings.interval, steadyRounds)
            else -> po0NextDelayMs(settings.interval, failures)
        }
        dueAt = when {
            screenOn -> now + delay
            failed && pendingNetwork && screenOffRetries < SCREEN_OFF_RETRIES -> {
                screenOffRetries++
                now + delay
            }
            else -> null
        }
    }

    private companion object {
        const val SCREEN_OFF_RETRIES = 12
    }
}

/**
 * Whether the Core should drop its connections now that a token's exit got
 * listed: once per network change, and again only for a token right behind.
 */
internal class Po0Reconnects {
    private var due = false
    private var lastAt: Long? = null

    fun networkChanged() {
        lastAt = null
    }

    fun listed() {
        due = true
    }

    fun take(now: Long, allowed: Boolean): Boolean {
        val last = lastAt
        val take = due && allowed && (last == null || now - last < REPEAT_WITHIN_MS)
        due = false
        if (take && last == null) lastAt = now
        return take
    }

    private companion object {
        const val REPEAT_WITHIN_MS = 3_000L
    }
}
