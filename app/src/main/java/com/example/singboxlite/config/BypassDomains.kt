package com.example.singboxlite.config

import java.net.IDN

/**
 * Domains that skip the proxy. Stored forms: "a.com" (domain and subdomains), ".a.com" (subdomains or a
 * whole TLD), "full:a.com" (that exact host only).
 */
object BypassDomains {

    data class Result(val domains: List<String>, val invalid: List<String>)

    private val separatorRegex = Regex("""[\s,;，、；"'\[\]]+""")
    private val schemeRegex = Regex("""^[a-z][a-z0-9+.-]*://""")
    private val portRegex = Regex(""":\d{1,5}$""")
    private val labelRegex = Regex("""^[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?$""")

    /** Accepts one entry per line (or comma separated); pasted URLs are reduced to their host name. */
    fun parse(input: String): Result {
        val domains = linkedSetOf<String>()
        val invalid = mutableListOf<String>()
        input.lineSequence().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
            .split(separatorRegex).filter { it.isNotEmpty() }.forEach { entry ->
            val domain = normalize(entry)
            if (domain != null) domains.add(domain) else invalid.add(entry)
        }
        return Result(domains.toList(), invalid)
    }

    private fun normalize(entry: String): String? {
        var value = entry.lowercase()
        val exact = value.startsWith("full:")
        value = value.removePrefix("full:").removePrefix("domain_suffix:").removePrefix("domain:")
        var host = value
            .replace(schemeRegex, "")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')
            .replace(portRegex, "")
            .trimEnd('.')
        if (host.startsWith("*.") || host.startsWith("+.")) host = host.substring(1)
        val subdomainsOnly = host.startsWith(".")
        val name = runCatching { IDN.toASCII(host.removePrefix("."), IDN.ALLOW_UNASSIGNED) }.getOrNull() ?: return null
        if (name.isEmpty() || name.length > 253) return null
        val labels = name.split('.')
        // An all-digit last label is an IP address, not a domain.
        if (!labels.all(labelRegex::matches) || labels.last().all(Char::isDigit)) return null
        // A bare word is far more likely a typo than a TLD; TLDs are written ".sg" or "*.sg".
        if (labels.size == 1 && !subdomainsOnly && !exact) return null
        return when {
            exact -> if (subdomainsOnly) null else "full:$name"
            subdomainsOnly -> ".$name"
            else -> name
        }
    }
}
