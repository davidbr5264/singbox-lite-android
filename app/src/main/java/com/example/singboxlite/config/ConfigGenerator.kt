package com.example.singboxlite.config

import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

data class NodeSummary(
    val tag: String,
    val displayName: String,
    val protocol: String,
    val server: String,
    val port: Int
) {
    /** Runs over UDP/QUIC, so a TCP connect to its port says nothing about it. */
    val usesUdp: Boolean get() = protocol == "HY2" || protocol == "TUIC"
}

data class BuildResult(val json: String, val skippedLinks: Int)

private data class ParsedNode(
    val summary: NodeSummary,
    val outbound: JSONObject,
    val domainHost: String?
)

object ConfigGenerator {

    private val ipv4Regex = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val uuidRegex = Regex("""^[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}$""")
    private val realityKeyRegex = Regex("""^[A-Za-z0-9_-]{43}$""")
    private val shortIdRegex = Regex("""^([0-9a-fA-F]{2}){0,8}$""")
    private val earlyDataRegex = Regex("""\?ed=(\d+)$""")
    private val insecureParamKeys = listOf("insecure", "allowInsecure", "allow_insecure")
    private val hysteria2Obfs = setOf("salamander", "gecko")
    private val tuicCongestionControls = setOf("cubic", "new_reno", "bbr")
    private val shadowsocksPlugins = setOf("", "obfs-local", "v2ray-plugin")
    // Split on commas only when another share link follows: query values such as alpn=h2,http/1.1 contain commas.
    private val linkSeparatorRegex = Regex(""",(?=\s*[A-Za-z][A-Za-z0-9+.-]*://)""")

    // Values accepted by sing-box 1.14; anything else aborts the whole config at startup.
    private val utlsFingerprints = setOf(
        "chrome", "firefox", "edge", "safari", "360", "qq", "ios", "android", "random", "randomized"
    )
    private val shadowsocks2022KeyLengths = mapOf(
        "2022-blake3-aes-128-gcm" to 16,
        "2022-blake3-aes-256-gcm" to 32,
        "2022-blake3-chacha20-poly1305" to 32
    )
    private val strongShadowsocksMethods = shadowsocks2022KeyLengths.keys + setOf(
        "aes-128-gcm", "aes-192-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305"
    )
    private val weakShadowsocksMethods = setOf(
        "none", "rc4-md5", "aes-128-ctr", "aes-192-ctr", "aes-256-ctr",
        "aes-128-cfb", "aes-192-cfb", "aes-256-cfb", "chacha20-ietf", "xchacha20"
    )

    /** The usable nodes, and how many links were dropped as invalid, unsupported or duplicate. */
    fun summarize(rawInput: String, strictTlsVerify: Boolean = true): Pair<List<NodeSummary>, Int> {
        val lines = decodeInputLines(rawInput)
        val nodes = parseLines(lines, strictTlsVerify).map { it.summary }
        return nodes to lines.size - nodes.size
    }

    private val tagSuffixRegex = Regex(""" \[[0-9a-f]{6}]$""")

    /** A node's tag without the link id that keeps it unique. */
    fun displayName(tag: String): String = tag.replace(tagSuffixRegex, "")

    fun buildConfigFromInput(
        rawInput: String,
        strictTlsVerify: Boolean = true,
        selectedNodeTag: String? = null,
        bypassDomains: List<String> = emptyList(),
        lanShare: LanShare = LanShare()
    ): BuildResult {
        val lines = decodeInputLines(rawInput)
        val allNodes = parseLines(lines, strictTlsVerify)
        require(allNodes.isNotEmpty()) {
            "No valid vless, hy2, tuic, trojan, ss, or anytls links found."
        }
        // A pinned node is the only one loaded: urltest would otherwise probe every node at each start.
        // Choosing another node (or Auto) rebuilds the config and reloads the core.
        val parsedNodes = allNodes.firstOrNull { it.summary.tag == selectedNodeTag }?.let(::listOf) ?: allNodes

        val proxyDomains = parsedNodes.mapNotNullTo(linkedSetOf()) { it.domainHost }
        val rootConfig = JSONObject().apply {
            // No log.output: core logs reach CommandServerHandler.writeDebugMessage(),
            // which libbox only calls when SetupOptions.debug is true (see BoxVpnService).
            put("log", JSONObject().apply {
                put("level", "warn") // info logs every destination
                put("timestamp", true)
            })

            // The Android system store also holds user-installed CAs, which could intercept the proxy and
            // DoH connections. Strict mode trusts only the Mozilla list built into sing-box.
            if (strictTlsVerify) put("certificate", JSONObject().apply { put("store", "mozilla") })

            put("dns", buildDnsSection(proxyDomains, bypassDomains))

            put("inbounds", JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "tun")
                    put("tag", "tun")
                    put("address", JSONArray().apply {
                        put("172.18.0.1/30")
                    })
                    put("mtu", 1400)
                    // No "stack": libbox is built without gVisor, so sing-box 1.14 resolves an unset stack
                    // to "system" (verified in sing-tun), which only works while this app's own package is
                    // inside the VPN (see BoxVpnService.applyPerAppRouting). From 1.15 an unset stack selects
                    // sing-tun's built-in stack, and an explicit "stack" is deprecated (removed in 1.17).
                    put("auto_route", true)
                    put("udp_timeout", "45s")
                    // One UDP session per destination IP instead of per app socket. VoIP/WebRTC (WhatsApp,
                    // Meet, ...) probes several peers from one socket; with a single shared session the
                    // first packet's route (e.g. a private-LAN candidate -> direct) would be applied to
                    // every later packet of that socket, so calls skipped the proxy or were rejected.
                    put("udp_mapping", "address_dependent")
                })
                if (lanShare.enabled) put(buildLanInbound(lanShare))
            })

            put("outbounds", JSONArray().apply {
                if (parsedNodes.size == 1) {
                    put(parsedNodes[0].outbound.put("tag", "proxy"))
                } else {
                    val nodeTags = parsedNodes.map { it.summary.tag }
                    put(JSONObject().apply {
                        put("type", "selector")
                        put("tag", "proxy")
                        put("outbounds", JSONArray().apply {
                            put("auto")
                            nodeTags.forEach { put(it) }
                        })
                        put("default", "auto")
                        put("interrupt_exist_connections", true)
                    })
                    put(JSONObject().apply {
                        put("type", "urltest")
                        put("tag", "auto")
                        put("outbounds", JSONArray().apply { nodeTags.forEach { put(it) } })
                        put("url", "https://cp.cloudflare.com/generate_204")
                        put("interval", "10m")
                        put("idle_timeout", "30m")
                        put("tolerance", 50)
                        put("interrupt_exist_connections", false)
                    })
                    parsedNodes.forEach { put(it.outbound) }
                }

                put(JSONObject().apply {
                    put("type", "direct")
                    put("tag", "direct")
                })
            })

            put("route", buildRouteSection(bypassDomains, lanShare.enabled))
        }

        return BuildResult(rootConfig.toString(), lines.size - allNodes.size)
    }

    // "mixed" serves HTTP and SOCKS5 on one port.
    private fun buildLanInbound(share: LanShare): JSONObject = JSONObject().apply {
        put("type", "mixed")
        put("tag", "lan")
        put("listen", "0.0.0.0")
        put("listen_port", share.port)
        if (share.requireAuth) {
            // An empty user list would mean "no authentication" to sing-box.
            require(share.username.isNotEmpty() && share.password.isNotEmpty()) {
                "LAN sharing needs a username and password."
            }
            put("users", JSONArray().apply {
                put(JSONObject().apply {
                    put("username", share.username)
                    put("password", share.password)
                })
            })
        }
    }

    private fun buildDnsSection(proxyDomains: Set<String>, bypassDomains: List<String>): JSONObject = JSONObject().apply {
        put("strategy", "ipv4_only")
        put("optimistic", true)
        put("servers", JSONArray().apply {
            put(JSONObject().apply {
                put("tag", "remote_dns")
                put("type", "https")
                put("server", "1.1.1.1")
                put("server_port", 443)
                put("path", "/dns-query")
                put("detour", "proxy")
                put("tls", JSONObject().apply {
                    put("enabled", true)
                    put("server_name", "cloudflare-dns.com")
                    put("min_version", "1.3")
                })
            })
            put(JSONObject().apply {
                put("tag", "remote_dns_google")
                put("type", "https")
                put("server", "8.8.8.8")
                put("server_port", 443)
                put("path", "/dns-query")
                put("detour", "proxy")
                put("tls", JSONObject().apply {
                    put("enabled", true)
                    put("server_name", "dns.google")
                    put("min_version", "1.3")
                })
            })
            put(JSONObject().apply {
                put("tag", "local_dns")
                put("type", "local")
            })
        })

        put("rules", JSONArray().apply {
            if (proxyDomains.isNotEmpty()) {
                put(JSONObject().apply {
                    put("action", "route")
                    put("server", "local_dns")
                    put("domain", JSONArray().apply {
                        proxyDomains.forEach { put(it) }
                    })
                })
            }
            put(JSONObject().apply {
                put("action", "predefined")
                put("rcode", "NXDOMAIN")
                put("domain_suffix", JSONArray().apply {
                    put(".onion")
                })
            })
            put(JSONObject().apply {
                put("action", "predefined")
                put("rcode", "NOERROR")
                put("query_type", JSONArray().apply {
                    put("SVCB")
                    put("HTTPS")
                    put("AAAA")
                })
            })
            put(JSONObject().apply {
                put("action", "route")
                put("server", "local_dns")
                put("domain_suffix", JSONArray().apply {
                    put(".lan")
                    put(".local")
                })
            })
            // Bypassed domains resolve on the physical network, so CDNs return addresses local to it.
            if (bypassDomains.isNotEmpty()) {
                put(JSONObject().apply {
                    put("action", "route")
                    put("server", "local_dns")
                    putBypassMatch(this, bypassDomains)
                })
            }
            put(JSONObject().apply {
                put("action", "route")
                put("server", "remote_dns_google")
                put("domain_suffix", JSONArray().apply {
                    put(".googleapis.com")
                    put(".gstatic.com")
                })
            })
        })

        put("final", "remote_dns")
    }

    // sing-box ORs "domain" (exact) with "domain_suffix" inside one rule.
    private fun putBypassMatch(rule: JSONObject, entries: List<String>) {
        val (exact, suffix) = entries.partition { it.startsWith("full:") }
        if (exact.isNotEmpty()) rule.put("domain", JSONArray().apply { exact.forEach { put(it.removePrefix("full:")) } })
        if (suffix.isNotEmpty()) rule.put("domain_suffix", JSONArray().apply { suffix.forEach { put(it) } })
    }

    private fun buildRouteSection(bypassDomains: List<String>, lanShare: Boolean): JSONObject = JSONObject().apply {
        put("default_domain_resolver", JSONObject().apply {
            put("server", "local_dns")
        })
        put("auto_detect_interface", true)

        put("rules", JSONArray().apply {
            // 1. Drop packets targeting TUN interface own IPv4 address to prevent routing loops
            put(JSONObject().apply {
                put("ip_cidr", JSONArray().apply { put("172.18.0.1/32") })
                put("action", "reject")
                put("method", "drop")
            })
            // The LAN proxy listens on every interface, so refuse clients that are not on a private network
            // and requests aimed at this phone's own loopback services.
            if (lanShare) {
                put(JSONObject().apply {
                    put("type", "logical")
                    put("mode", "and")
                    put("rules", JSONArray().apply {
                        put(JSONObject().apply { put("inbound", JSONArray().apply { put("lan") }) })
                        put(JSONObject().apply {
                            put("source_ip_cidr", JSONArray().apply {
                                put("10.0.0.0/8")
                                put("172.16.0.0/12")
                                put("192.168.0.0/16")
                                put("127.0.0.0/8")
                            })
                            put("invert", true)
                        })
                    })
                    put("action", "reject")
                })
                put(JSONObject().apply {
                    put("inbound", JSONArray().apply { put("lan") })
                    put("ip_cidr", JSONArray().apply { put("127.0.0.0/8") })
                    put("action", "reject")
                })
            }
            // 2. Sniff protocols & hijack plain DNS to sing-box DNS engine before any IPv6/UDP reject rules
            put(JSONObject().apply { put("action", "sniff") })
            // sing-box closes STUN sessions after 10 s of silence by default. A call that is ringing, on
            // hold or muted can be quiet for longer, and a new session would get a new proxy-side port,
            // which the call relay does not know. Applies to STUN/TURN/WhatsApp relay traffic only.
            put(JSONObject().apply {
                put("type", "logical")
                put("mode", "or")
                put("rules", JSONArray().apply {
                    put(JSONObject().apply { put("protocol", JSONArray().apply { put("stun") }) })
                    put(JSONObject().apply {
                        put("network", JSONArray().apply { put("udp") })
                        put("port", JSONArray().apply { put(3478); put(5349); put(19302) })
                    })
                })
                put("action", "route-options")
                put("udp_timeout", "3m")
            })
            put(JSONObject().apply {
                put("type", "logical")
                put("mode", "or")
                put("rules", JSONArray().apply {
                    put(JSONObject().apply { put("port", JSONArray().apply { put(53) }) })
                    put(JSONObject().apply { put("protocol", JSONArray().apply { put("dns") }) })
                })
                put("action", "hijack-dns")
            })
            // 3. Reject IPv6 traffic (prevents IPv6 leaks & IPv6 multicast noise)
            put(JSONObject().apply {
                put("ip_version", 6)
                put("action", "reject")
            })
            // User bypass list, matched on the sniffed TLS SNI / HTTP Host / QUIC name. It precedes the
            // rejects below so that bypassed sites may also use QUIC directly.
            if (bypassDomains.isNotEmpty()) {
                put(JSONObject().apply {
                    putBypassMatch(this, bypassDomains)
                    put("action", "route")
                    put("outbound", "direct")
                })
            }
            // 4. Reject QUIC (forces HTTP/2 over TCP), local discovery (mDNS/LLMNR/NetBIOS/SSDP/SMB),
            //    link-local, CGNAT, multicast and broadcast ranges. STUN/TURN (3478, 5349, 19302) is NOT
            //    blocked: it carries WhatsApp / WebRTC call setup, and through the proxy it reveals only
            //    the proxy's address. QUIC is matched by sniffed protocol, so UDP/443 STUN-TURN still works.
            put(JSONObject().apply {
                put("type", "logical")
                put("mode", "or")
                put("rules", JSONArray().apply {
                    put(JSONObject().apply {
                        put("network", JSONArray().apply { put("udp") })
                        put("protocol", JSONArray().apply { put("quic") })
                    })
                    put(JSONObject().apply {
                        put("network", JSONArray().apply { put("udp") })
                        put("port", JSONArray().apply {
                            put(1900)
                            put(5353)
                        })
                    })
                    put(JSONObject().apply {
                        put("port", JSONArray().apply {
                            put(137)
                            put(138)
                            put(139)
                            put(445)
                            put(5355)
                        })
                    })
                    put(JSONObject().apply {
                        put("ip_cidr", JSONArray().apply {
                            put("100.64.0.0/10")
                            put("169.254.0.0/16")
                            put("224.0.0.0/3")
                            put("255.255.255.255/32")
                        })
                    })
                })
                put("action", "reject")
            })
            // 5. Refuse DoT on the TUN resolver so Android's automatic Private DNS falls back to port 53 at
            //    once. Other DoT servers go through the proxy, so a Private DNS hostname keeps working.
            put(JSONObject().apply {
                put("ip_cidr", JSONArray().apply { put("172.18.0.2/32") })
                put("port", JSONArray().apply { put(853) })
                put("action", "reject")
            })
            // 6. Direct route strictly for RFC1918 LAN CIDRs (prevents CGNAT & link-local bypass)
            put(JSONObject().apply {
                put("ip_cidr", JSONArray().apply {
                    put("10.0.0.0/8")
                    put("172.16.0.0/12")
                    put("192.168.0.0/16")
                })
                put("action", "route")
                put("outbound", "direct")
            })
        })

        put("final", "proxy")
    }

    private fun JSONObject.applyDialOptions(isDomain: Boolean) {
        put("connect_timeout", "10s")
        if (isDomain) put("domain_resolver", "local_dns")
    }

    private fun decodeFlexibleBase64(input: String): String? {
        val compact = input.filterNot { it.isWhitespace() }
        if (compact.isEmpty()) return null
        val standard = compact.replace('-', '+').replace('_', '/')
        val padded = when (standard.length % 4) {
            2 -> "$standard=="
            3 -> "$standard="
            else -> standard
        }
        return runCatching {
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun decodeInputLines(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()

        val expanded = if (!trimmed.contains("://")) {
            decodeFlexibleBase64(trimmed) ?: trimmed
        } else {
            trimmed
        }

        return expanded.lines()
            .flatMap { it.split(linkSeparatorRegex) }
            .map { it.trim() }
            .filter { it.contains("://") }
    }

    private fun parseLines(lines: List<String>, strictTlsVerify: Boolean): List<ParsedNode> =
        try {
            // The same link twice would give two outbounds with one tag, which sing-box refuses to start.
            val seenTags = HashSet<String>()
            lines.mapIndexedNotNull { idx, link ->
                parseSingleNode(link, idx + 1, strictTlsVerify)?.takeIf { seenTags.add(it.summary.tag) }
            }
        } finally {
            queryCache.remove() // do not keep the last link's key material alive on this thread
        }

    private fun normalizeLegacyShadowsocksUri(link: String): String {
        if (!link.startsWith("ss://", ignoreCase = true) || link.contains("@")) return link
        val body = link.substring(5)
        val hashIdx = body.indexOf('#')
        val withoutFrag = if (hashIdx >= 0) body.substring(0, hashIdx) else body
        val fragment = if (hashIdx >= 0) body.substring(hashIdx) else ""
        val queryIdx = withoutFrag.indexOf('?')
        val encoded = if (queryIdx >= 0) withoutFrag.substring(0, queryIdx) else withoutFrag
        val query = if (queryIdx >= 0) withoutFrag.substring(queryIdx) else ""

        val decoded = decodeFlexibleBase64(encoded) ?: return link
        val atIdx = decoded.lastIndexOf('@')
        if (atIdx <= 0) return link
        val creds = decoded.substring(0, atIdx)
        val hostPort = decoded.substring(atIdx + 1)
        val colonIdx = creds.indexOf(':')
        if (colonIdx <= 0) return link
        val encodedUserInfo = "${Uri.encode(creds.substring(0, colonIdx))}:${Uri.encode(creds.substring(colonIdx + 1))}"
        return "ss://$encodedUserInfo@$hostPort$query$fragment"
    }

    private fun parseSingleNode(
        rawLink: String,
        index: Int,
        strictTlsVerify: Boolean
    ): ParsedNode? {
        val link = normalizeLegacyShadowsocksUri(rawLink)
        val uri = runCatching { Uri.parse(link) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.trim('[', ']')?.takeIf { it.isNotEmpty() } ?: return null
        val port = uri.port.takeIf { it in 1..65535 } ?: return null

        val protocolLabel = when (scheme) {
            "vless" -> "VLESS"
            "hy2", "hysteria2" -> "HY2"
            "tuic" -> "TUIC"
            "trojan" -> "TROJAN"
            "ss" -> "SS"
            "anytls" -> "ANYTLS"
            else -> return null
        }

        // Decode exactly once: userInfo and fragment are already decoded, so decoding them again corrupts '%'.
        val userInfo = Uri.decode(uri.encodedUserInfo.orEmpty())
        val displayName = uri.fragment?.takeIf { it.isNotBlank() } ?: "$scheme-$index"
        // Derived from the link, not from its position: deleting or reordering other links keeps this
        // node's selection and test results.
        val tag = "$displayName [${linkId(rawLink)}]"
        val domainHost = host.takeIf { !isIpLiteral(it) }
        val isDomain = domainHost != null

        val outbound = when (scheme) {
            "vless" -> parseVless(uri, tag, host, port, userInfo, isDomain, strictTlsVerify)
            "hy2", "hysteria2" -> parseHysteria2(uri, tag, host, port, userInfo, isDomain, strictTlsVerify)
            "tuic" -> parseTuic(uri, tag, host, port, userInfo, isDomain, strictTlsVerify)
            "trojan" -> parseTrojan(uri, tag, host, port, userInfo, isDomain, strictTlsVerify)
            "ss" -> parseShadowsocks(uri, tag, host, port, userInfo, isDomain, strictTlsVerify)
            "anytls" -> parseAnyTls(uri, tag, host, port, userInfo, isDomain, strictTlsVerify)
            else -> null
        } ?: return null

        return ParsedNode(
            summary = NodeSummary(
                tag = tag,
                displayName = displayName,
                protocol = protocolLabel,
                server = host,
                port = port
            ),
            outbound = outbound,
            domainHost = domainHost
        )
    }

    private fun parseVless(
        uri: Uri,
        tag: String,
        host: String,
        port: Int,
        uuid: String,
        isDomain: Boolean,
        strictTlsVerify: Boolean
    ): JSONObject? {
        val security = getParam(uri, "security")?.lowercase() ?: "none"
        val flow = getParam(uri, "flow").orEmpty().removeSuffix("-udp443")
        val type = transportType(uri) ?: return null
        val encryption = getParam(uri, "encryption").orEmpty()
        if (!uuidRegex.matches(uuid)) return null
        if (encryption.isNotEmpty() && encryption != "none") return null
        if (flow.isNotEmpty() && flow != "xtls-rprx-vision") return null
        if (security == "reality" && !hasValidRealityParams(uri)) return null
        val hasTls = security == "tls" || security == "reality"
        if (strictTlsVerify && !hasTls) return null

        return JSONObject().apply {
            put("type", "vless")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("uuid", uuid)
            put("packet_encoding", "xudp")
            applyDialOptions(isDomain = isDomain)
            if (flow.isNotEmpty() && type == "tcp" && hasTls) {
                put("flow", flow)
            }
            if (hasTls) {
                put("tls", buildTlsBlock(uri, host, isReality = security == "reality", strictTlsVerify = strictTlsVerify))
            }
            buildTransportBlock(uri, type)?.let { put("transport", it) }
            forceHttp11ForUpgradeTransports(this, type)
        }
    }

    // WebSocket and HTTPUpgrade need HTTP/1.1; links often advertise alpn=h2,http/1.1, which negotiates h2.
    private fun forceHttp11ForUpgradeTransports(outbound: JSONObject, type: String) {
        if (type != "ws" && type != "httpupgrade") return
        val tls = outbound.optJSONObject("tls") ?: return
        if (tls.has("alpn")) tls.put("alpn", JSONArray().apply { put("http/1.1") })
    }

    private fun parseHysteria2(
        uri: Uri,
        tag: String,
        host: String,
        port: Int,
        password: String,
        isDomain: Boolean,
        strictTlsVerify: Boolean
    ): JSONObject? {
        val obfs = getParam(uri, "obfs")?.lowercase()?.takeIf { it.isNotBlank() && it != "none" }
        if (obfs != null && (obfs !in hysteria2Obfs || getParam(uri, "obfs-password").isNullOrEmpty())) {
            return null
        }

        return JSONObject().apply {
            put("type", "hysteria2")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("password", password)
            applyDialOptions(isDomain = isDomain)
            // Port hopping: mport=20000-30000 (or a comma list). server_port stays as the fallback.
            parseHopPorts(getParam(uri, "mport"))?.let { put("server_ports", it) }
            if (obfs != null) {
                put("obfs", JSONObject().apply {
                    put("type", obfs)
                    put("password", getParam(uri, "obfs-password").orEmpty())
                })
            }
            put("tls", buildTlsBlock(uri, host, isReality = false, strictTlsVerify = strictTlsVerify, isQuic = true))
        }
    }

    /** "20000-30000,40000" -> ["20000:30000","40000:40000"]; null when absent or malformed (the node then uses its single port). */
    private fun parseHopPorts(raw: String?): JSONArray? {
        if (raw.isNullOrBlank()) return null
        val ranges = JSONArray()
        for (part in raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }) {
            val bounds = part.split("-", ":").map { it.trim().toIntOrNull() }
            val start = bounds.getOrNull(0) ?: return null
            val end = if (bounds.size == 1) start else bounds.getOrNull(1) ?: return null
            if (bounds.size > 2 || start !in 1..65535 || end !in 1..65535 || start > end) return null
            ranges.put("$start:$end")
        }
        return ranges.takeIf { it.length() > 0 }
    }

    private fun parseTuic(
        uri: Uri,
        tag: String,
        host: String,
        port: Int,
        userInfo: String,
        isDomain: Boolean,
        strictTlsVerify: Boolean
    ): JSONObject? {
        val parts = userInfo.split(":", limit = 2)
        val password = parts.getOrElse(1) { "" }
        if (!uuidRegex.matches(parts[0])) return null
        val congestion = getParam(uri, "congestion_control")
            ?.takeIf { it in tuicCongestionControls } ?: "bbr"
        val udpRelayMode = getParam(uri, "udp_relay_mode")
            ?.takeIf { it == "native" || it == "quic" } ?: "native"

        return JSONObject().apply {
            put("type", "tuic")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("uuid", parts.getOrElse(0) { "" })
            if (password.isNotEmpty()) put("password", password)
            put("congestion_control", congestion)
            put("udp_relay_mode", udpRelayMode)
            put("heartbeat", "10s")
            applyDialOptions(isDomain = isDomain)
            put("tls", buildTlsBlock(uri, host, isReality = false, strictTlsVerify = strictTlsVerify, isQuic = true))
        }
    }

    private fun parseTrojan(
        uri: Uri,
        tag: String,
        host: String,
        port: Int,
        password: String,
        isDomain: Boolean,
        strictTlsVerify: Boolean
    ): JSONObject? {
        val security = getParam(uri, "security")?.lowercase() ?: "tls"
        val type = transportType(uri) ?: return null
        if (security == "reality" && !hasValidRealityParams(uri)) return null
        if (strictTlsVerify && security == "none") return null
        return JSONObject().apply {
            put("type", "trojan")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("password", password)
            applyDialOptions(isDomain = isDomain)
            if (security != "none") {
                put("tls", buildTlsBlock(uri, host, isReality = security == "reality", strictTlsVerify = strictTlsVerify))
            }
            buildTransportBlock(uri, type)?.let { put("transport", it) }
            forceHttp11ForUpgradeTransports(this, type)
        }
    }

    private fun parseAnyTls(
        uri: Uri,
        tag: String,
        host: String,
        port: Int,
        password: String,
        isDomain: Boolean,
        strictTlsVerify: Boolean
    ): JSONObject? {
        val isReality = getParam(uri, "security")?.lowercase() == "reality"
        if (isReality && !hasValidRealityParams(uri)) return null
        return JSONObject().apply {
            put("type", "anytls")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("password", password)
            applyDialOptions(isDomain = isDomain)
            put("tls", buildTlsBlock(uri, host, isReality = isReality, strictTlsVerify = strictTlsVerify))
        }
    }

    private fun parseShadowsocks(
        uri: Uri,
        tag: String,
        host: String,
        port: Int,
        userInfo: String,
        isDomain: Boolean,
        strictTlsVerify: Boolean
    ): JSONObject? {
        val decoded = if (userInfo.contains(":")) {
            userInfo
        } else {
            decodeFlexibleBase64(userInfo) ?: userInfo
        }
        val parts = decoded.split(":", limit = 2)
        val method = parts.getOrElse(0) { "aes-256-gcm" }.trim().lowercase()
        val password = parts.getOrElse(1) { "" }
        if (method !in strongShadowsocksMethods && method !in weakShadowsocksMethods) return null
        if (strictTlsVerify && method in weakShadowsocksMethods) return null
        shadowsocks2022KeyLengths[method]?.let { length ->
            val keysValid = password.split(":").all { key ->
                runCatching { Base64.decode(key, Base64.DEFAULT).size }.getOrNull() == length
            }
            if (!keysValid) return null
        }

        val pluginParts = getParam(uri, "plugin")?.trim().orEmpty().split(";", limit = 2)
        val pluginName = pluginParts[0].trim().let { if (it == "simple-obfs") "obfs-local" else it }
        if (pluginName !in shadowsocksPlugins) return null

        return JSONObject().apply {
            put("type", "shadowsocks")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("method", method)
            put("password", password)
            if (pluginName.isNotEmpty()) {
                put("plugin", pluginName)
                pluginParts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { put("plugin_opts", it) }
            }
            applyDialOptions(isDomain = isDomain)
        }
    }

    private fun buildTlsBlock(
        uri: Uri,
        defaultServerName: String,
        isReality: Boolean,
        strictTlsVerify: Boolean,
        isQuic: Boolean = false
    ): JSONObject {
        val sni = getParam(uri, "sni")?.takeIf { it.isNotBlank() } ?: defaultServerName
        val fp = getParam(uri, "fp")?.lowercase()?.takeIf { it in utlsFingerprints } ?: "chrome"
        val alpnRaw = getParam(uri, "alpn")
        val linkRequestsInsecure = insecureParamKeys
            .any { getParam(uri, it) == "1" || getParam(uri, it).equals("true", ignoreCase = true) }
        val insecure = !isReality && !strictTlsVerify && linkRequestsInsecure

        return JSONObject().apply {
            put("enabled", true)
            put("server_name", sni)
            if (!isQuic) {
                put("min_version", "1.2")
            }
            put("insecure", insecure)

            if (!alpnRaw.isNullOrBlank()) {
                val alpnList = alpnRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                if (alpnList.isNotEmpty()) {
                    put("alpn", JSONArray().apply { alpnList.forEach { put(it) } })
                }
            }

            if (!isQuic) {
                put("utls", JSONObject().apply {
                    put("enabled", true)
                    put("fingerprint", fp)
                })
            }

            if (isReality) {
                put("reality", JSONObject().apply {
                    put("enabled", true)
                    put("public_key", getParam(uri, "pbk").orEmpty())
                    put("short_id", getParam(uri, "sid").orEmpty())
                })
            }
        }
    }

    private fun hasValidRealityParams(uri: Uri): Boolean =
        realityKeyRegex.matches(getParam(uri, "pbk").orEmpty()) &&
            shortIdRegex.matches(getParam(uri, "sid").orEmpty())

    /** Normalised transport name, or null when sing-box cannot speak it (xhttp, kcp, header obfuscation, ...). */
    private fun transportType(uri: Uri): String? {
        val type = getParam(uri, "type")?.lowercase()?.takeIf { it.isNotBlank() } ?: "tcp"
        return when (type) {
            // "raw" is Xray's newer name for plain TCP.
            "tcp", "raw" -> "tcp".takeIf { getParam(uri, "headerType").orEmpty() in setOf("", "none") }
            "ws", "grpc", "http", "h2", "httpupgrade" -> type
            else -> null
        }
    }

    private fun buildTransportBlock(uri: Uri, type: String): JSONObject? = when (type) {
        "ws" -> JSONObject().apply {
            put("type", "ws")
            // Xray links often carry early data as "/path?ed=2048"; sing-box wants it as separate fields.
            var path = getParam(uri, "path") ?: "/"
            var earlyData = getParam(uri, "ed")?.toIntOrNull()
            earlyDataRegex.find(path)?.let {
                earlyData = it.groupValues[1].toIntOrNull()
                path = path.substring(0, it.range.first)
            }
            put("path", path)
            getParam(uri, "host")?.takeIf { it.isNotBlank() }?.let { hostHeader ->
                put("headers", JSONObject().apply { put("Host", hostHeader) })
            }
            earlyData?.takeIf { it > 0 }?.let { ed ->
                put("max_early_data", ed)
                put("early_data_header_name", getParam(uri, "eh") ?: "Sec-WebSocket-Protocol")
            }
        }
        "grpc" -> JSONObject().apply {
            put("type", "grpc")
            put("service_name", getParam(uri, "serviceName") ?: "")
        }
        "http", "h2" -> JSONObject().apply {
            put("type", "http")
            put("path", getParam(uri, "path") ?: "/")
            getParam(uri, "host")?.takeIf { it.isNotBlank() }?.let { hostHeader ->
                put("host", JSONArray().apply {
                    hostHeader.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { put(it) }
                })
            }
        }
        "httpupgrade" -> JSONObject().apply {
            put("type", "httpupgrade")
            put("path", getParam(uri, "path") ?: "/")
            getParam(uri, "host")?.takeIf { it.isNotBlank() }?.let { put("host", it) }
        }
        else -> null
    }

    private class QueryParams(val raw: String, val values: Map<String, String>)

    // A link asks for ~10-20 parameters. Its query is split and decoded once and kept for the next
    // lookups, instead of being re-split on each one. Links are parsed one after another per thread.
    private val queryCache = ThreadLocal<QueryParams?>()

    private fun splitQuery(rawQuery: String): QueryParams {
        val values = HashMap<String, String>()
        for (pair in rawQuery.split("&")) {
            val eqIdx = pair.indexOf('=')
            val key = Uri.decode(if (eqIdx >= 0) pair.substring(0, eqIdx) else pair)
            // The first occurrence of a repeated key wins.
            if (key !in values) values[key] = Uri.decode(if (eqIdx >= 0) pair.substring(eqIdx + 1) else "")
        }
        return QueryParams(rawQuery, values)
    }

    private fun getParam(uri: Uri, key: String): String? {
        val rawQuery = uri.encodedQuery ?: return null
        val params = queryCache.get()?.takeIf { it.raw == rawQuery }
            ?: splitQuery(rawQuery).also { queryCache.set(it) }
        return params.values[key]
    }

    private fun linkId(link: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(link.trim().substringBefore('#').toByteArray(Charsets.UTF_8))
        return digest.take(3).joinToString("") { "%02x".format(it) }
    }

    private fun isIpLiteral(host: String): Boolean =
        ipv4Regex.matches(host) || host.contains(":")
}
