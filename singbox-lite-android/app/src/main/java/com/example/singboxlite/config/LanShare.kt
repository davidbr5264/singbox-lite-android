package com.example.singboxlite.config

import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

/** HTTP + SOCKS5 proxy offered to other devices on the same Wi-Fi, hotspot or USB tether. */
data class LanShare(
    val enabled: Boolean = false,
    val port: Int = DEFAULT_PORT,
    val requireAuth: Boolean = true,
    val username: String = DEFAULT_USER,
    val password: String = ""
) {
    companion object {
        const val DEFAULT_PORT = 2080
        const val DEFAULT_USER = "lan"
        val PORT_RANGE = 1024..65535

        // No look-alike characters: the password gets typed on another device.
        private const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
        // Mobile data and VPN interfaces can carry private addresses too, but are not a LAN.
        private val nonLanInterfaces = listOf("tun", "rmnet", "ccmni", "clat", "v4-", "ppp", "dummy")

        fun randomPassword(): String {
            val random = SecureRandom()
            return String(CharArray(10) { ALPHABET[random.nextInt(ALPHABET.length)] })
        }

        /** Private IPv4 addresses other devices can reach this phone on. */
        fun localAddresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { nif -> nif.isUp && !nif.isLoopback && nonLanInterfaces.none(nif.name::startsWith) }
                .flatMap { it.inetAddresses.toList() }
                .filter { it is Inet4Address && it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
        }.getOrDefault(emptyList())
    }
}
