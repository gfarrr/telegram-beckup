package com.example.network

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.compose.runtime.Immutable
import com.example.data.prefs.BackupSettingsState
import com.example.data.prefs.NetworkPolicyMode

@Immutable
data class ActiveNetworkSnapshot(
    val isConnected: Boolean,
    val isValidated: Boolean,
    val isWifi: Boolean,
    val isCellular: Boolean,
    val isMetered: Boolean,
    val transportLabel: String
)

sealed class PolicyCheckResult {
    data object Allowed : PolicyCheckResult()
    data class BlockedByNetwork(val reason: String) : PolicyCheckResult()
    data class BlockedByDeviceState(val reason: String) : PolicyCheckResult()
}

/**
 * Mengelola pemeriksaan jaringan aktif yang benar-benar membedakan Wi-Fi vs Data Seluler
 * melalui ConnectivityManager & NetworkCapabilities, serta memeriksa status daya/baterai.
 */
open class NetworkPolicyManager(private val context: Context) {

    fun getActiveNetworkSnapshot(): ActiveNetworkSnapshot {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return ActiveNetworkSnapshot(false, false, false, false, true, "Tidak Diketahui")

        val primaryCaps = runCatching {
            cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        }.getOrNull()

        val caps = if (primaryCaps != null && primaryCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            primaryCaps
        } else {
            runCatching {
                @Suppress("DEPRECATION")
                cm.allNetworks.asSequence()
                    .mapNotNull { net -> runCatching { cm.getNetworkCapabilities(net) }.getOrNull() }
                    .firstOrNull { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
            }.getOrNull() ?: primaryCaps
        }

        if (caps == null) {
            @Suppress("DEPRECATION")
            val legacyInfo = runCatching { cm.activeNetworkInfo }.getOrNull()
            @Suppress("DEPRECATION")
            if (legacyInfo != null && legacyInfo.isConnected) {
                @Suppress("DEPRECATION")
                val isWifiLegacy = legacyInfo.type == ConnectivityManager.TYPE_WIFI ||
                    legacyInfo.type == ConnectivityManager.TYPE_ETHERNET
                @Suppress("DEPRECATION")
                val isCellLegacy = legacyInfo.type == ConnectivityManager.TYPE_MOBILE
                return ActiveNetworkSnapshot(
                    isConnected = true,
                    isValidated = true,
                    isWifi = isWifiLegacy,
                    isCellular = isCellLegacy,
                    isMetered = !isWifiLegacy,
                    transportLabel = if (isWifiLegacy) "Wi-Fi Aktif" else "Data Seluler Aktif"
                )
            }
            return ActiveNetworkSnapshot(false, false, false, false, true, "Terputus")
        }

        @Suppress("DEPRECATION")
        val legacyConnected = runCatching { cm.activeNetworkInfo?.isConnected == true }.getOrDefault(false)
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
            legacyConnected
        val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) || hasInternet
        val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        val isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val isMetered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

        val label = when {
            !hasInternet -> "Tidak Ada Internet"
            isWifi && isCellular -> "Wi-Fi + Seluler"
            isWifi -> "Wi-Fi Aktif"
            isCellular -> "Data Seluler Aktif"
            else -> "Jaringan Lainnya"
        }

        return ActiveNetworkSnapshot(
            isConnected = hasInternet,
            isValidated = isValidated,
            isWifi = isWifi,
            isCellular = isCellular,
            isMetered = isMetered,
            transportLabel = label
        )
    }

    open fun evaluateUploadAllowed(
        settings: BackupSettingsState,
        fileSizeBytes: Long,
        isManualTrigger: Boolean = false
    ): PolicyCheckResult {
        val net = getActiveNetworkSnapshot()
        if (!net.isConnected) {
            return PolicyCheckResult.BlockedByNetwork("Tidak ada koneksi internet aktif.")
        }

        when (settings.networkPolicy) {
            NetworkPolicyMode.WIFI_ONLY -> {
                if (!net.isWifi || net.isCellular && !net.isWifi) {
                    return PolicyCheckResult.BlockedByNetwork(
                        "Kebijakan jaringan disetel ke 'Wi-Fi saja'. Menunggu koneksi Wi-Fi."
                    )
                }
            }
            NetworkPolicyMode.CELLULAR_ONLY -> {
                if (!net.isCellular || net.isWifi) {
                    return PolicyCheckResult.BlockedByNetwork(
                        "Kebijakan jaringan disetel ke 'Data seluler saja'. Matikan Wi-Fi atau ubah kebijakan."
                    )
                }
            }
            NetworkPolicyMode.WIFI_AND_CELLULAR -> {
                if (!net.isWifi && !net.isCellular) {
                    // Allow ethernet/VPN fallback if internet is available
                }
            }
        }

        // Check defer large files on cellular (>25 MiB) when not manually triggered
        val largeThresholdBytes = 25L * 1024L * 1024L
        if (!isManualTrigger &&
            settings.deferLargeFilesOnCellular &&
            net.isCellular &&
            !net.isWifi &&
            fileSizeBytes > largeThresholdBytes
        ) {
            return PolicyCheckResult.BlockedByNetwork(
                "File besar (>25 MB) ditunda pada jaringan seluler sesuai pengaturan."
            )
        }

        if (!isManualTrigger) {
            val batteryStatus = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (batteryStatus != null) {
                val status = batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                val level = batteryStatus.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = batteryStatus.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else 100

                if (settings.requireCharging && !isCharging) {
                    return PolicyCheckResult.BlockedByDeviceState(
                        "Auto Backup menunggu perangkat diisi daya."
                    )
                }
                if (settings.pauseOnLowBattery && !isCharging && batteryPct <= 18) {
                    return PolicyCheckResult.BlockedByDeviceState(
                        "Auto Backup ditunda karena baterai lemah ($batteryPct%)."
                    )
                }
            }
        }

        return PolicyCheckResult.Allowed
    }

    @Volatile
    private var networkCallbackRegistered = false

    private val networkCallbackLock = Any()
    private var lastKnownUsable: Boolean = false
    private var lastTransportMask: Int = 0
    private var lastCallbackNotifiedMs: Long = 0L

    private fun computeTransportMask(caps: NetworkCapabilities): Int {
        var mask = 0
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        ) {
            mask = mask or 1
        }
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            mask = mask or 2
        }
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            mask = mask or 4
        }
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
            mask = mask or 8
        }
        return mask
    }

    private fun shouldNotifyNetworkTransition(caps: NetworkCapabilities?): Boolean {
        val now = System.currentTimeMillis()
        val isUsable = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val mask = if (caps != null) computeTransportMask(caps) else 0
        synchronized(networkCallbackLock) {
            if (!isUsable) {
                lastKnownUsable = false
                lastTransportMask = 0
                return false
            }
            val becameUsable = !lastKnownUsable
            val transportChanged = mask != lastTransportMask
            val cooldownElapsed = (now - lastCallbackNotifiedMs) >= 15_000L
            if (becameUsable || (transportChanged && cooldownElapsed)) {
                lastKnownUsable = true
                lastTransportMask = mask
                lastCallbackNotifiedMs = now
                return true
            }
            lastKnownUsable = true
            if (transportChanged) {
                lastTransportMask = mask
            }
            return false
        }
    }

    fun registerNetworkChangeCallback(onNetworkReady: () -> Unit) {
        if (networkCallbackRegistered) return
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val initialCaps = runCatching {
                cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            }.getOrNull()
            synchronized(networkCallbackLock) {
                lastKnownUsable = initialCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                lastTransportMask = if (initialCaps != null) computeTransportMask(initialCaps) else 0
            }
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    super.onAvailable(network)
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                    val shouldNotify = if (caps != null) {
                        shouldNotifyNetworkTransition(caps)
                    } else {
                        val now = System.currentTimeMillis()
                        synchronized(networkCallbackLock) {
                            val becameUsable = !lastKnownUsable
                            val cooldownElapsed = (now - lastCallbackNotifiedMs) >= 15_000L
                            if (becameUsable || cooldownElapsed) {
                                lastKnownUsable = true
                                lastCallbackNotifiedMs = now
                                true
                            } else {
                                false
                            }
                        }
                    }
                    if (shouldNotify) {
                        onNetworkReady()
                    }
                }

                override fun onCapabilitiesChanged(
                    network: android.net.Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    super.onCapabilitiesChanged(network, networkCapabilities)
                    if (shouldNotifyNetworkTransition(networkCapabilities)) {
                        onNetworkReady()
                    }
                }

                override fun onLost(network: android.net.Network) {
                    super.onLost(network)
                    val stillConnected = getActiveNetworkSnapshot().isConnected
                    if (!stillConnected) {
                        synchronized(networkCallbackLock) {
                            lastKnownUsable = false
                            lastTransportMask = 0
                        }
                    }
                }
            })
            networkCallbackRegistered = true
        }
    }
}
