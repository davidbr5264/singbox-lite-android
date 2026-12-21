package com.example.singboxlite.config

/** When the tunnel starts without the user pressing Connect. */
data class AutoConnect(
    val onBoot: Boolean = false,
    val onUntrustedWifi: Boolean = false,
    val trustedSsids: List<String> = emptyList()
) {
    val isOff: Boolean get() = !onBoot && !onUntrustedWifi

    /** A name that cannot be read (no location access) is never trusted, so the VPN fails closed. */
    fun isTrusted(ssid: String?): Boolean = ssid != null && ssid in trustedSsids

    fun summary(): String = when {
        onBoot && onUntrustedWifi -> "Boot + untrusted Wi-Fi"
        onBoot -> "On boot"
        onUntrustedWifi -> "Untrusted Wi-Fi"
        else -> "Off"
    }

    companion object {
        const val MAX_SSIDS = 64
        private const val MAX_SSID_CHARS = 32

        /** One Wi-Fi name per line; quotes (as Android prints them) are dropped, duplicates removed. */
        fun parseSsids(text: String): List<String> =
            text.lineSequence()
                .map { it.trim().removeSurrounding("\"") }
                .filter { it.isNotEmpty() && it.length <= MAX_SSID_CHARS }
                .distinct()
                .take(MAX_SSIDS)
                .toList()
    }
}
