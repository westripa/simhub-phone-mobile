package local.simhub.phone.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log

/**
 * Discovers, resolves, and applies Android voice-call audio output routes
 * (Bluetooth SCO/BLE headset, wired/USB headset, built-in earpiece, speaker).
 */
object AudioRouteHelper {
    private const val TAG = "AudioRouteHelper"

    const val ROUTE_EARPIECE = "earpiece"
    const val ROUTE_SPEAKER = "speaker"
    const val ROUTE_WIRED = "wired"
    const val ROUTE_BLUETOOTH = "bluetooth"

    data class RouteOption(
        val route: String,
        val label: String,
        val deviceId: Int? = null,
    ) {
        fun toMap(): Map<String, Any?> = mapOf(
            "route" to route,
            "label" to label,
            if (deviceId != null) "device_id" to deviceId else "device_id" to null,
        )
    }

    fun normalizeRoute(raw: String?): String = when (raw?.trim()?.lowercase()) {
        ROUTE_SPEAKER -> ROUTE_SPEAKER
        ROUTE_WIRED -> ROUTE_WIRED
        ROUTE_BLUETOOTH -> ROUTE_BLUETOOTH
        else -> ROUTE_EARPIECE
    }

    fun routeForDeviceType(type: Int): String? = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_HEARING_AID -> ROUTE_BLUETOOTH
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE -> ROUTE_WIRED
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> ROUTE_EARPIECE
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> ROUTE_SPEAKER
        else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            type == AudioDeviceInfo.TYPE_BLE_HEADSET
        ) {
            ROUTE_BLUETOOTH
        } else {
            null
        }
    }

    fun listAvailableRoutes(context: Context): List<Map<String, Any?>> {
        val audio = context.getSystemService(AudioManager::class.java)
            ?: return defaultRoutes().map { it.toMap() }
        val rawDevices: List<AudioDeviceInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audio.availableCommunicationDevices }.getOrElse { emptyList() }
        } else {
            runCatching { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }
                .getOrElse { emptyList() }
        }

        val options = mutableListOf<RouteOption>()
        val seen = LinkedHashSet<Pair<String, String>>()
        for (dev in rawDevices) {
            val route = routeForDeviceType(dev.type) ?: continue
            val label = labelForDevice(route, dev)
            if (seen.add(route to label)) {
                options.add(RouteOption(route = route, label = label, deviceId = dev.id))
            }
        }
        if (options.none { it.route == ROUTE_EARPIECE }) {
            options.add(RouteOption(route = ROUTE_EARPIECE, label = "听筒"))
        }
        if (options.none { it.route == ROUTE_SPEAKER }) {
            options.add(RouteOption(route = ROUTE_SPEAKER, label = "扬声器"))
        }

        return options
            .sortedWith(compareBy<RouteOption> { sortOrder(it.route) }.thenBy { it.label })
            .map { it.toMap() }
    }

    fun preferredInitialRoute(context: Context): String {
        val routes = listAvailableRoutes(context)
        return when {
            routes.any { it["route"] == ROUTE_BLUETOOTH } -> ROUTE_BLUETOOTH
            routes.any { it["route"] == ROUTE_WIRED } -> ROUTE_WIRED
            else -> ROUTE_EARPIECE
        }
    }

    fun currentRoute(context: Context): String {
        val audio = context.getSystemService(AudioManager::class.java) ?: return ROUTE_EARPIECE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val active = runCatching { audio.communicationDevice }.getOrNull()
            if (active != null) {
                routeForDeviceType(active.type)?.let { return it }
            }
        }
        @Suppress("DEPRECATION")
        if (runCatching { audio.isBluetoothScoOn }.getOrDefault(false)) {
            return ROUTE_BLUETOOTH
        }
        @Suppress("DEPRECATION")
        if (runCatching { audio.isSpeakerphoneOn }.getOrDefault(false)) {
            return ROUTE_SPEAKER
        }
        val wiredConnected = runCatching {
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .any { routeForDeviceType(it.type) == ROUTE_WIRED }
        }.getOrDefault(false)
        if (wiredConnected) return ROUTE_WIRED
        return ROUTE_EARPIECE
    }

    fun applyRoute(context: Context, route: String, deviceId: Int? = null): Boolean {
        val normalized = normalizeRoute(route)
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        runCatching { audio.mode = AudioManager.MODE_IN_COMMUNICATION }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = runCatching { audio.availableCommunicationDevices }.getOrElse { emptyList() }
            val exact = if (deviceId != null) {
                devices.firstOrNull { it.id == deviceId && routeForDeviceType(it.type) == normalized }
            } else {
                null
            }
            val target = exact ?: pickPreferredDevice(devices, normalized)
            var accepted = false
            if (target != null) {
                accepted = runCatching { audio.setCommunicationDevice(target) }
                    .onFailure { Log.w(TAG, "setCommunicationDevice failed: ${it.message}") }
                    .getOrDefault(false)
                Log.i(TAG, "setCommunicationDevice route=$normalized type=${target.type} accepted=$accepted")
            }
            @Suppress("DEPRECATION")
            runCatching { audio.isSpeakerphoneOn = (normalized == ROUTE_SPEAKER) }
            return accepted
        }

        @Suppress("DEPRECATION")
        return runCatching {
            if (normalized == ROUTE_BLUETOOTH) {
                audio.startBluetoothSco()
                audio.isBluetoothScoOn = true
                audio.isSpeakerphoneOn = false
            } else {
                if (audio.isBluetoothScoOn) {
                    audio.isBluetoothScoOn = false
                    audio.stopBluetoothSco()
                }
                audio.isSpeakerphoneOn = (normalized == ROUTE_SPEAKER)
            }
            true
        }.onFailure { err ->
            Log.e(TAG, "legacy audio route=$normalized failed: ${err.message}")
        }.getOrDefault(false)
    }

    fun clearRoute(context: Context) {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audio.clearCommunicationDevice() }
        }
        @Suppress("DEPRECATION")
        runCatching {
            if (audio.isBluetoothScoOn) {
                audio.isBluetoothScoOn = false
                audio.stopBluetoothSco()
            }
            audio.isSpeakerphoneOn = false
        }
    }

    private fun pickPreferredDevice(devices: List<AudioDeviceInfo>, route: String): AudioDeviceInfo? {
        return when (route) {
            ROUTE_BLUETOOTH -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                        ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                        ?: devices.firstOrNull { routeForDeviceType(it.type) == ROUTE_BLUETOOTH }
                } else {
                    devices.firstOrNull { routeForDeviceType(it.type) == ROUTE_BLUETOOTH }
                }
            }
            ROUTE_WIRED -> {
                devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
                    ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
                    ?: devices.firstOrNull { routeForDeviceType(it.type) == ROUTE_WIRED }
            }
            ROUTE_SPEAKER -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            else -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
        }
    }

    private fun labelForDevice(route: String, device: AudioDeviceInfo): String {
        return when (route) {
            ROUTE_EARPIECE -> "听筒"
            ROUTE_SPEAKER -> "扬声器"
            ROUTE_BLUETOOTH, ROUTE_WIRED -> {
                val raw = device.productName?.toString()?.trim().orEmpty()
                if (raw.isNotEmpty() && !raw.equals(Build.MODEL, ignoreCase = true)) {
                    raw.take(24)
                } else if (route == ROUTE_BLUETOOTH) {
                    "蓝牙耳机"
                } else {
                    "有线耳机"
                }
            }
            else -> "听筒"
        }
    }

    private fun sortOrder(route: String): Int = when (route) {
        ROUTE_BLUETOOTH -> 0
        ROUTE_WIRED -> 1
        ROUTE_EARPIECE -> 2
        ROUTE_SPEAKER -> 3
        else -> 4
    }

    private fun defaultRoutes(): List<RouteOption> = listOf(
        RouteOption(route = ROUTE_EARPIECE, label = "听筒"),
        RouteOption(route = ROUTE_SPEAKER, label = "扬声器"),
    )
}
