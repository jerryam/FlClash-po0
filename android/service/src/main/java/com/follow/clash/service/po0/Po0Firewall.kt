package com.follow.clash.service.po0

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.getSystemService
import com.follow.clash.common.GlobalState
import com.follow.clash.common.registerReceiverCompat
import com.follow.clash.core.Core
import com.google.gson.JsonObject
import java.net.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps the current exit's /24 on every po0 token's whitelist while a FlClash
 * service runs or the app is open, so swiping the app away keeps it going.
 *
 * Each round reads the whitelist (read-only, it takes no slot) and adds the
 * exit only when it is missing. While the VPN runs, every request goes on a
 * socket the VPN service protects, so it leaves on the physical network.
 * With the screen off, only a network change starts a round.
 */
object Po0Firewall {
    private const val PREFERENCES = "po0"
    private const val SETTINGS_KEY = "settings"
    private const val NETWORK_DELAY_MS = 300L
    private const val OTHER_NETWORK_DELAY_MS = 2_000L
    private const val SERVICE_DELAY_MS = 2_000L
    private const val PARALLEL_TOKENS = 4
    private const val RECONNECT_WAIT_MS = 500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val lock = Any()
    private val requests = Dispatchers.IO.limitedParallelism(PARALLEL_TOKENS)
    private val clients = mutableMapOf<String, Po0Client>()
    private val status = MutableStateFlow(Po0Status())
    private val logs = MutableSharedFlow<String>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val context: Context
        get() = GlobalState.application
    private val connectivity by lazy { context.getSystemService<ConnectivityManager>() }

    private var started = false
    private var settings = Po0Settings()
    private val services = LinkedHashSet<Service>()
    private var uiCount = 0
    private val schedule = Po0Schedule()
    private val networkStates = mutableMapOf<Network, NetworkState>()
    private var bestNetwork: Network? = null
    private var watchingBest = false
    private val unlisted = mutableSetOf<String>()
    private val reconnects = Po0Reconnects()
    private var round: Job? = null

    private data class NetworkState(val validated: Boolean = false, val addresses: List<String> = emptyList())

    private val shouldRun: Boolean
        get() = (services.isNotEmpty() || uiCount > 0) && settings.activeTokens.isNotEmpty()

    fun settingsJson(): String {
        ensureStarted()
        return synchronized(lock) { settings.toJson() }
    }

    /** Saves the settings and returns them as kept, invalid tokens dropped. */
    fun updateSettings(json: String): String {
        ensureStarted()
        val next = Po0Settings.fromJson(json)
        val dropped = synchronized(lock) {
            settings = next
            schedule.settingsChanged()
            val tokens = next.tokens.map { it.token }.toSet()
            status.update { it.copy(results = it.results.filterKeys(tokens::contains)) }
            (clients.keys - tokens).mapNotNull(clients::remove)
        }
        // A round still using a removed token's client could open it again.
        if (dropped.isNotEmpty()) interruptRound()
        dropped.forEach(Po0Client::reset)
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putString(SETTINGS_KEY, next.toJson())
            .apply()
        kick()
        return next.toJson()
    }

    /** Sends the status, then every status change and log line, as JSON. */
    fun observe(target: CoroutineScope, onEvent: (String) -> Unit): Job = target.launch {
        launch { logs.collect { onEvent(it) } }
        status.collect { onEvent(it.toJson()) }
    }

    fun attachUi() {
        ensureStarted()
        synchronized(lock) { uiCount++ }
        kick()
    }

    fun detachUi() {
        synchronized(lock) { uiCount = (uiCount - 1).coerceAtLeast(0) }
    }

    fun runNow() {
        synchronized(lock) {
            if (!shouldRun) return
            schedule.manual()
            status.update { it.copy(busy = true) }
        }
        kick()
    }

    fun kick() = kick(0)

    internal fun attachService(service: Service) {
        ensureStarted()
        synchronized(lock) { services.add(service) }
        interruptRound()
        kick(SERVICE_DELAY_MS)
    }

    internal fun detachService(service: Service) {
        synchronized(lock) { services.remove(service) }
        interruptRound()
        kick(SERVICE_DELAY_MS)
    }

    private fun kick(delayMs: Long, debounce: Boolean = false) {
        synchronized(lock) {
            if (!shouldRun) {
                schedule.cancel()
                return
            }
            schedule.kick(now(), delayMs, debounce)
        }
        wake.trySend(Unit)
    }

    private fun now() = System.nanoTime() / 1_000_000

    private fun ensureStarted() {
        synchronized(lock) {
            if (started) return
            started = true
            settings = Po0Settings.fromJson(
                context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(SETTINGS_KEY, null),
            )
            schedule.screen(context.getSystemService<PowerManager>()?.isInteractive ?: true)
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        context.registerReceiverCompat(screenReceiver, filter)
        runCatching { connectivity?.registerNetworkCallback(networkRequest, networkCallback) }
            .onFailure { log("无法监听网络变化：$it", warning = true) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            synchronized(lock) { watchingBest = true }
            runCatching {
                connectivity?.registerBestMatchingNetworkCallback(
                    networkRequest,
                    bestNetworkCallback,
                    Handler(Looper.getMainLooper()),
                )
            }.onFailure {
                synchronized(lock) { watchingBest = false }
                log("无法监听网络切换：$it", warning = true)
            }
        }
        scope.launch { loop() }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> onScreen(true)
                Intent.ACTION_SCREEN_OFF -> onScreen(false)
            }
        }
    }

    private fun onScreen(on: Boolean) {
        if (!synchronized(lock) { schedule.screen(on) }) return
        interruptRound()
        kick()
    }

    private val networkRequest = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()

    // The exit moves with a network's addresses, or when validation hands the default to another network.
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            updateNetwork(network) { it.copy(validated = validated) }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val addresses = po0AddressKeys(linkProperties.linkAddresses.map { it.address })
            updateNetwork(network) { it.copy(addresses = addresses) }
        }

        override fun onLost(network: Network) {
            val changed = synchronized(lock) {
                networkStates.remove(network) != null && (bestNetwork == null || bestNetwork == network)
            }
            if (changed) onNetworkChanged()
        }
    }

    // The system can move to another network while the one it leaves stays up and unchanged, as
    // from a weak Wi-Fi to mobile data. The request excludes VPNs, so this is the network under ours.
    private val bestNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val changed = synchronized(lock) { (bestNetwork != network).also { bestNetwork = network } }
            if (changed) onNetworkChanged()
        }

        override fun onLost(network: Network) {
            synchronized(lock) { if (bestNetwork == network) bestNetwork = null }
        }
    }

    private fun updateNetwork(network: Network, change: (NetworkState) -> NetworkState) {
        var changed = false
        var usable = false
        var other = false
        synchronized(lock) {
            val previous = networkStates[network]
            val next = change(previous ?: NetworkState())
            networkStates[network] = next
            if (!watchingBest) {
                changed = previous != next
            } else if (network == bestNetwork) {
                changed = previous?.addresses.orEmpty() != next.addresses
                usable = next.validated && previous?.validated != true
            } else {
                other = previous != next
            }
        }
        when {
            changed -> onNetworkChanged()
            usable -> onNetworkUsable()
            other -> onOtherNetworkChanged()
        }
    }

    private fun onNetworkChanged() {
        synchronized(lock) {
            schedule.networkChanged()
            reconnects.networkChanged()
        }
        interruptRound()
        kick(NETWORK_DELAY_MS, debounce = true)
    }

    /** A switch to this network is reported apart; should that not come, a look over new connections finds it. */
    private fun onOtherNetworkChanged() {
        val idle = synchronized(lock) { if (round == null) clients.values.toList() else emptyList() }
        idle.forEach(Po0Client::reset)
        kick(OTHER_NETWORK_DELAY_MS)
    }

    /**
     * The network in use got through to the internet. After a switch, waiting
     * longer to connect is pointless now; otherwise it was cut off in between,
     * as when a router redials, and may have come back with another exit.
     */
    private fun onNetworkUsable() {
        val (switching, connected) = synchronized(lock) {
            schedule.afterSwitch to clients.values.any { it.connected }
        }
        when {
            !switching -> onNetworkChanged()
            !connected -> {
                interruptRound()
                kick()
            }
        }
    }

    /** Drops the connections, and the round using them: it would wait out a network that is gone. */
    private fun interruptRound() {
        val open = synchronized(lock) {
            round?.cancel()
            clients.values.toList()
        }
        open.forEach(Po0Client::reset)
    }

    private fun prepareSocket(socket: Socket) {
        val vpn = synchronized(lock) { services.firstNotNullOfOrNull { it as? VpnService } }
        if (vpn != null) {
            if (!vpn.protect(socket)) throw Po0RouteUnavailable("请求无法绕过 VPN")
            return
        }
        val manager = connectivity ?: return
        val active = manager.activeNetwork ?: return
        if (manager.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
            throw Po0RouteUnavailable("VPN 正在启停，稍后重试")
        }
    }

    private suspend fun loop() {
        while (true) {
            val wait = synchronized(lock) { schedule.dueAt?.let { (it - now()).coerceAtLeast(0) } }
            when {
                wait == null -> wake.receive()
                wait > 0 -> withTimeoutOrNull(wait) { wake.receive() }
                else -> runRound()
            }
        }
    }

    private suspend fun runRound() {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                round()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log("检查出错：$error", warning = true)
                finish(settled = null)
            }
        }
        synchronized(lock) { round = job }
        job.join()
        synchronized(lock) {
            round = null
            if (job.isCancelled) schedule.abandonRound()
        }
    }

    private suspend fun round() {
        val timeouts: Po0Timeouts
        val tokens = synchronized(lock) {
            schedule.startRound()
            timeouts = schedule.timeouts
            if (!shouldRun) {
                status.update { it.copy(busy = false) }
                return
            }
            settings.activeTokens
        }
        val firstListed = CompletableDeferred<Unit>()
        val results = coroutineScope {
            // One slow token does not keep the others' connections waiting.
            val early = launch {
                firstListed.await()
                delay(RECONNECT_WAIT_MS)
                reconnect()
            }
            tokens.map { entry ->
                async(requests) {
                    val result = try {
                        whitelist(entry, timeouts)
                    } catch (error: Po0RouteUnavailable) {
                        Po0Result(Po0ResultType.ERROR, System.currentTimeMillis(), message = error.message)
                    }
                    currentCoroutineContext().ensureActive()
                    put(entry, result)
                    if (result.type == Po0ResultType.APPLIED && noteListed(entry)) firstListed.complete(Unit)
                    result
                }
            }.awaitAll().also { early.cancel() }
        }
        reconnect()
        finish(po0SettledState(results))
    }

    /** Whether this is news: the token's exit was found missing before. */
    private fun noteListed(entry: Po0Token): Boolean = synchronized(lock) {
        unlisted.remove(entry.token).also { if (it) reconnects.listed() }
    }

    /**
     * The Core reconnects right after a network change, before the exit is
     * listed. po0 drops those attempts, and each would sit out its own timeout.
     */
    private fun reconnect() {
        val due = synchronized(lock) {
            reconnects.take(now(), allowed = schedule.afterSwitch && services.isNotEmpty())
        }
        if (due) Core.updateNetwork(dns = null, interfaceChanged = true)
    }

    private suspend fun whitelist(entry: Po0Token, timeouts: Po0Timeouts): Po0Result {
        val client = synchronized(lock) { clients.getOrPut(entry.token) { Po0Client(prepare = ::prepareSocket) } }
        val checked = client.check(entry.token, timeouts)
        if (checked.type != Po0ResultType.NOT_APPLIED) return checked
        // Kept through a cut-short round: its add may have arrived, and the next one finds the exit listed.
        synchronized(lock) { unlisted += entry.token }
        val added = client.add(entry.token, timeouts)
        if (added.type == Po0ResultType.APPLIED) {
            log("${entry.label}：已加白 ${po0C24Of(added.currentIp.orEmpty())}")
            return added
        }
        // A refused add says nothing of the list, and the page shows how full it is.
        return added.copy(
            currentIp = added.currentIp ?: checked.currentIp,
            whitelist = added.whitelist.ifEmpty { checked.whitelist },
            limit = added.limit ?: checked.limit,
        )
    }

    private fun put(entry: Po0Token, result: Po0Result) {
        val previous = status.value.results[entry.token]
        status.update { it.copy(results = it.results + (entry.token to result)) }
        if (previous?.type != result.type || previous?.currentIp != result.currentIp) {
            log("${entry.label}：${describePo0Result(result)}", warning = result.type == Po0ResultType.ERROR)
        }
    }

    private fun finish(settled: Set<String>?) {
        synchronized(lock) {
            schedule.finishRound(now(), failed = settled == null, settled, settings, shouldRun)
            val tokens = settings.tokens.map { it.token }.toSet()
            status.update {
                it.copy(
                    results = it.results.filterKeys(tokens::contains),
                    lastRound = System.currentTimeMillis(),
                    busy = schedule.manualPending,
                )
            }
        }
    }

    private fun log(message: String, warning: Boolean = false) {
        GlobalState.log("[po0] $message")
        logs.tryEmit(
            JsonObject().apply {
                addProperty("type", "log")
                addProperty("level", if (warning) "warning" else "info")
                addProperty("message", "[po0] $message")
            }.toString(),
        )
    }
}
