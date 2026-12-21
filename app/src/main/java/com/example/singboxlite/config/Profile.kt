package com.example.singboxlite.config

/** A named set of share links (or one subscription). Only the active profile is connected. */
data class Profile(val id: String, val name: String)

data class ProfileState(val profiles: List<Profile>, val activeId: String) {
    val active: Profile get() = profiles.firstOrNull { it.id == activeId } ?: profiles.first()
}
