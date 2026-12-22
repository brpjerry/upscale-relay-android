package org.upscalerelay.android

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque

/** A relay server advertised over mDNS/DNS-SD on the local network. */
data class DiscoveredServer(
    val serviceName: String,
    val host: String,
    val port: Int,
)

/** A service seen on the network, its address not looked up yet. [handle] is the platform's record of it. */
internal class FoundService(val name: String, val handle: Any? = null)

/** What [ServerDiscovery] needs from Android's NsdManager. The calls may throw a RuntimeException. */
internal interface ServiceDirectory {
    fun startBrowsing(listener: Listener)

    fun stopBrowsing()

    /** Looks up the address of [service]; [onFailed] gets the platform's error code. */
    fun resolve(service: FoundService, onResolved: (host: String?, port: Int) -> Unit, onFailed: (Int) -> Unit)

    interface Listener {
        fun onFound(service: FoundService)
        fun onLost(name: String)
        fun onStartFailed(errorCode: Int)
    }
}

/**
 * Browses `_upscalerelay._tcp` with Android NSD. Discovery augments — never
 * replaces — manual host entry: results only feed a suggestion list.
 *
 * NsdManager can only resolve one service at a time, so found services are
 * queued and resolved serially. A lookup that fails goes to the back of the
 * queue after a short delay, a few times at most: Android announces a service
 * once, so nothing else would ask again.
 */
class ServerDiscovery internal constructor(
    private val directory: ServiceDirectory,
    private val runLater: (delayMillis: Long, action: () -> Unit) -> Unit,
    private val warn: (String) -> Unit,
) {
    constructor(context: Context) : this(
        directory = NsdServiceDirectory(context),
        runLater = { delayMillis, action -> Handler(Looper.getMainLooper()).postDelayed(action, delayMillis) },
        warn = { Log.w(TAG, it) },
    )

    private val mutableServers = MutableStateFlow<List<DiscoveredServer>>(emptyList())
    val servers: StateFlow<List<DiscoveredServer>> = mutableServers.asStateFlow()

    /** One announcement of a service, until it is lost, given up on or discovery stops. */
    private class Announced(val service: FoundService) {
        var failures = 0
    }

    private val lock = Any()
    private val announced = mutableMapOf<String, Announced>()
    private val resolveQueue = ArrayDeque<Announced>()
    private var resolving = false
    private var browsing: ServiceDirectory.Listener? = null

    /** Does nothing while discovery runs, so it is safe to call whenever it might have failed to start. */
    fun start() {
        synchronized(lock) {
            if (browsing != null) return
            val listener = Browsing()
            browsing = listener
            try {
                directory.startBrowsing(listener)
            } catch (error: RuntimeException) {
                warn("NSD discovery unavailable: ${error.message}")
                browsing = null
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            if (browsing == null) return
            browsing = null
            forgetAllLocked()
            runCatching { directory.stopBrowsing() }
                .onFailure { warn("NSD discovery did not stop: ${it.message}") }
        }
    }

    private inner class Browsing : ServiceDirectory.Listener {
        override fun onFound(service: FoundService) {
            synchronized(lock) {
                if (browsing !== this || service.name in announced || announced.size >= MAX_SERVICES) return
                val entry = Announced(service)
                announced[service.name] = entry
                resolveQueue.addLast(entry)
                resolveNextLocked()
            }
        }

        override fun onLost(name: String) {
            synchronized(lock) {
                if (browsing !== this) return
                announced.remove(name)?.let(resolveQueue::remove)
                mutableServers.value = mutableServers.value.filterNot { it.serviceName == name }
            }
        }

        override fun onStartFailed(errorCode: Int) {
            synchronized(lock) {
                if (browsing !== this) return
                warn("NSD discovery failed to start: error $errorCode")
                browsing = null
                forgetAllLocked()
            }
        }
    }

    // Older Android versions cannot cancel a lookup. The one in flight keeps
    // its slot until its callback returns, even across a restart.
    private fun forgetAllLocked() {
        resolveQueue.clear()
        announced.clear()
        mutableServers.value = emptyList()
    }

    private fun resolveNextLocked() {
        if (resolving) return
        val next = resolveQueue.pollFirst() ?: return
        resolving = true
        try {
            directory.resolve(
                next.service,
                onResolved = { host, port ->
                    settle(next) {
                        if (host != null && port > 0) {
                            val server = DiscoveredServer(next.service.name, host, port)
                            mutableServers.value =
                                mutableServers.value.filterNot { it.serviceName == server.serviceName } + server
                        } else {
                            retryLaterLocked(next, "no address")
                        }
                    }
                },
                onFailed = { errorCode -> settle(next) { retryLaterLocked(next, "error $errorCode") } },
            )
        } catch (error: RuntimeException) {
            settle(next) { retryLaterLocked(next, error.message ?: "unavailable") }
        }
    }

    /** Ends the lookup of [entry]. [outcome] counts only if that announcement still stands; the next one runs. */
    private fun settle(entry: Announced, outcome: () -> Unit) {
        synchronized(lock) {
            resolving = false
            if (announced[entry.service.name] === entry) outcome()
            resolveNextLocked()
        }
    }

    private fun retryLaterLocked(entry: Announced, reason: String) {
        val name = entry.service.name
        entry.failures += 1
        if (entry.failures >= MAX_ATTEMPTS) {
            warn("NSD lookup of '$name' failed ($reason); giving up until it is announced again")
            // Out of the way, so a later announcement is taken.
            announced.remove(name)
            return
        }
        warn("NSD lookup of '$name' failed ($reason); trying again")
        runLater(RETRY_DELAY_MILLIS * entry.failures) {
            synchronized(lock) {
                if (announced[name] === entry) {
                    resolveQueue.addLast(entry)
                    resolveNextLocked()
                }
            }
        }
    }

    companion object {
        private const val TAG = "RelayDiscovery"
        const val SERVICE_TYPE = "_upscalerelay._tcp"
        private const val MAX_SERVICES = 64

        /** Lookups per announcement, the first included. */
        internal const val MAX_ATTEMPTS = 4
        private const val RETRY_DELAY_MILLIS = 1_000L
    }
}

private class NsdServiceDirectory(context: Context) : ServiceDirectory {
    private val nsd = context.applicationContext
        .getSystemService(Context.NSD_SERVICE) as NsdManager
    private var active: NsdManager.DiscoveryListener? = null

    override fun startBrowsing(listener: ServiceDirectory.Listener) {
        val platformListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = listener.onStartFailed(errorCode)

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType.trimEnd('.') == ServerDiscovery.SERVICE_TYPE) {
                    listener.onFound(FoundService(service.serviceName, service))
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) = listener.onLost(service.serviceName)
        }
        nsd.discoverServices(ServerDiscovery.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, platformListener)
        active = platformListener
    }

    override fun stopBrowsing() {
        active?.let(nsd::stopServiceDiscovery)
        active = null
    }

    @Suppress("DEPRECATION") // registerServiceInfoCallback needs API 34; minSdk is 29.
    override fun resolve(
        service: FoundService,
        onResolved: (host: String?, port: Int) -> Unit,
        onFailed: (Int) -> Unit,
    ) = nsd.resolveService(
        service.handle as NsdServiceInfo,
        object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = onFailed(errorCode)

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) =
                onResolved(serviceInfo.host?.hostAddress, serviceInfo.port)
        },
    )
}
