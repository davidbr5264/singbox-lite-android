package com.example.singboxlite.config

/** A named VPN configuration: links, node selection, TLS policy, app routing, and bypass domains. */
data class Profile(val id: String, val name: String)

data class ProfileState(val profiles: List<Profile>, val activeId: String) {
    val active: Profile get() = profiles.firstOrNull { it.id == activeId } ?: profiles.first()
}
