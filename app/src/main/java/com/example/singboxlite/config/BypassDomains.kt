package com.example.singboxlite.config

import java.net.IDN

/** Domains that skip the proxy. An entry covers the domain and its subdomains; a leading dot means subdomains only. */
object BypassDomains {

    data class Result(val domains: List<String>, val invalid: List<String>)

    private val separatorRegex = Regex("""[\s,;]+""")
    private val schemeRegex = Regex("""^[a-z][a-z0-9+.-]*://""")
    private val labelRegex = Regex("""^[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?$""")

    /** Accepts one entry per line (or comma separated); pasted URLs are reduced to their host name. */
    fun parse(input: String): Result {
        val domains = linkedSetOf<String>()
        val invalid = mutableListOf<String>()
        input.split(separatorRegex).filter { it.isNotEmpty() }.forEach { entry ->
            val domain = normalize(entry)
            if (domain != null) domains.add(domain) else invalid.add(entry)
        }
        return Result(domains.toList(), invalid)
    }

    private fun normalize(entry: String): String? {
        var host = entry.lowercase()
            .replace(schemeRegex, "")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')
            .substringBefore(':')
            .trimEnd('.')
        if (host.startsWith("*.")) host = host.substring(1)
        val subdomainsOnly = host.startsWith(".")
        val name = runCatching { IDN.toASCII(host.removePrefix("."), IDN.ALLOW_UNASSIGNED) }.getOrNull() ?: return null
        if (name.isEmpty() || name.length > 253) return null
        val labels = name.split('.')
        // An all-digit last label is an IP address, not a domain.
        if (!labels.all(labelRegex::matches) || labels.last().all(Char::isDigit)) return null
        return if (subdomainsOnly) ".$name" else name
    }
}
