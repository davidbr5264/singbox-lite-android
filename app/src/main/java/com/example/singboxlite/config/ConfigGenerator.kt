package com.example.singboxlite.config

import android.net.Uri
import android.util.Base64
import kotlinx.serialization.json.*
import java.net.URLDecoder

data class NodeSummary(
    val tag: String,
    val displayName: String,
    val protocol: String,
    val server: String,
    val port: Int
)

private data class ParsedNode(
    val summary: NodeSummary,
    val outbound: JsonObject,
    val domainHost: String?
)

object ConfigGenerator {

    private val compactJson = Json {
        prettyPrint = false
        encodeDefaults = true
    }

    private val ipv4Regex = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    fun extractNodeSummaries(rawInput: String): List<NodeSummary> =
        parseAllNodes(rawInput, strictTlsVerify = true).map { it.summary }

    fun buildConfigFromInput(
        rawInput: String,
        strictTlsVerify: Boolean = true,
        logOutputPath: String? = null,
        selectedNodeTag: String? = null,
        cacheDbPath: String? = null
    ): String {
        val parsedNodes = parseAllNodes(rawInput, strictTlsVerify)
        require(parsedNodes.isNotEmpty()) {
            "No valid vless, hy2, tuic, trojan, ss, or anytls links found."
        }

        val proxyDomains = parsedNodes.mapNotNullTo(linkedSetOf()) { it.domainHost }
        val allOutbounds = buildJsonArray {
            if (parsedNodes.size == 1) {
                add(
                    JsonObject(
                        parsedNodes[0].outbound.toMutableMap().apply {
                            put("tag", JsonPrimitive("proxy"))
                        }
                    )
                )
            } else {
                val nodeTags = parsedNodes.map { it.summary.tag }
                val effectiveDefault = selectedNodeTag?.takeIf { nodeTags.contains(it) } ?: "auto"
                add(
                    buildJsonObject {
                        put("type", "selector")
                        put("tag", "proxy")
                        putJsonArray("outbounds") {
                            add("auto")
                            nodeTags.forEach { add(it) }
                        }
                        put("default", effectiveDefault)
                        put("interrupt_exist_connections", true)
                    }
                )
                add(buildAutoUrlTestOutbound(nodeTags))
                parsedNodes.forEach { add(it.outbound) }
            }

            add(
                buildJsonObject {
                    put("type", "direct")
                    put("tag", "direct")
                    applyMobileDialOptions(isDomain = false, isTcpBased = false)
                }
            )
        }

        val rootConfig = buildJsonObject {
            putJsonObject("log") {
                put("level", "info")
                logOutputPath?.let { put("output", it) }
                put("timestamp", true)
            }

            put("dns", buildDnsSection(proxyDomains))

            putJsonArray("inbounds") {
                add(
                    buildJsonObject {
                        put("type", "tun")
                        put("tag", "tun")
                        putJsonArray("address") {
                            add("172.18.0.1/30")
                            add("fdfe:dcba:9876::1/126")
                        }
                        put("mtu", 1400)
                        put("auto_route", true)
                        put("udp_timeout", "1m")
                    }
                )
            }

            put("outbounds", allOutbounds)

            putJsonObject("route") {
                putJsonObject("default_domain_resolver") {
                    put("server", "local_dns")
                }
                put("auto_detect_interface", true)

                putJsonArray("rules") {
                    add(
                        buildJsonObject {
                            putJsonArray("network") { add("udp") }
                            putJsonArray("port") {
                                add(135); add(137); add(138); add(139); add(5353)
                            }
                            put("action", "reject")
                        }
                    )
                    add(
                        buildJsonObject {
                            putJsonArray("ip_cidr") {
                                add("224.0.0.0/3")
                                add("ff00::/8")
                            }
                            put("action", "reject")
                        }
                    )
                    add(
                        buildJsonObject {
                            putJsonArray("ip_cidr") {
                                add("172.18.0.1/32")
                                add("fdfe:dcba:9876::1/128")
                            }
                            put("action", "reject")
                            put("method", "drop")
                        }
                    )
                    add(buildJsonObject { put("action", "sniff") })
                    add(
                        buildJsonObject {
                            put("type", "logical")
                            put("mode", "or")
                            putJsonArray("rules") {
                                add(buildJsonObject { putJsonArray("port") { add(53) } })
                                add(buildJsonObject { putJsonArray("protocol") { add("dns") } })
                            }
                            put("action", "hijack-dns")
                        }
                    )
                    add(
                        buildJsonObject {
                            putJsonArray("port") { add(853) }
                            put("outbound", "direct")
                        }
                    )
                    add(
                        buildJsonObject {
                            putJsonArray("network") { add("udp") }
                            putJsonArray("port") { add(443) }
                            put("action", "reject")
                        }
                    )
                    add(
                        buildJsonObject {
                            put("ip_version", 6)
                            put("action", "reject")
                        }
                    )
                    add(
                        buildJsonObject {
                            put("outbound", "direct")
                            put("ip_is_private", true)
                        }
                    )
                }

                put("final", "proxy")
            }

            if (!cacheDbPath.isNullOrBlank()) {
                putJsonObject("experimental") {
                    putJsonObject("cache_file") {
                        put("enabled", true)
                        put("path", cacheDbPath)
                        put("store_dns", true)
                    }
                }
            }
        }

        return compactJson.encodeToString(JsonObject.serializer(), rootConfig)
    }

    private fun buildDnsSection(proxyDomains: Set<String>): JsonObject = buildJsonObject {
        put("strategy", "ipv4_only")
        putJsonArray("servers") {
            add(
                buildJsonObject {
                    put("tag", "remote_dns")
                    put("type", "https")
                    put("server", "1.1.1.1")
                    put("server_port", 443)
                    put("path", "/dns-query")
                    put("detour", "proxy")
                    putJsonObject("tls") {
                        put("enabled", true)
                        put("server_name", "cloudflare-dns.com")
                    }
                }
            )
            add(
                buildJsonObject {
                    put("tag", "local_dns")
                    put("type", "local")
                    put("prefer_go", true)
                }
            )
        }

        putJsonArray("rules") {
            add(
                buildJsonObject {
                    put("action", "predefined")
                    put("rcode", "NOERROR")
                    putJsonArray("query_type") {
                        add("SVCB")
                        add("HTTPS")
                    }
                }
            )
            add(
                buildJsonObject {
                    put("action", "predefined")
                    put("rcode", "NOERROR")
                    putJsonArray("query_type") { add("AAAA") }
                }
            )
            add(
                buildJsonObject {
                    put("server", "local_dns")
                    putJsonArray("domain_suffix") {
                        add(".lan")
                        add(".local")
                    }
                }
            )
            if (proxyDomains.isNotEmpty()) {
                add(
                    buildJsonObject {
                        put("server", "local_dns")
                        putJsonArray("domain") {
                            proxyDomains.forEach { add(it) }
                        }
                    }
                )
            }
        }

        put("final", "remote_dns")
    }

    private fun buildAutoUrlTestOutbound(nodeTags: List<String>): JsonObject = buildJsonObject {
        put("type", "urltest")
        put("tag", "auto")
        putJsonArray("outbounds") {
            nodeTags.forEach { add(it) }
        }
        put("url", "https://1.1.1.1/generate_204")
        put("interval", "3m")
        put("tolerance", 50)
        put("interrupt_exist_connections", false)
    }

    private fun JsonObjectBuilder.applyMobileDialOptions(isDomain: Boolean, isTcpBased: Boolean) {
        put("connect_timeout", "5s")
        if (isDomain) put("domain_resolver", "local_dns")
        if (isTcpBased) {
            put("tcp_keep_alive", "45s")
            put("tcp_keep_alive_interval", "15s")
        }
    }

    private fun decodeInputLines(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()

        val expanded = if (!trimmed.contains("://")) {
            runCatching {
                String(Base64.decode(trimmed, Base64.DEFAULT or Base64.NO_WRAP), Charsets.UTF_8)
            }.getOrDefault(trimmed)
        } else {
            trimmed
        }

        return expanded.lines()
            .flatMap { it.split(",") }
            .map { it.trim() }
            .filter { it.contains("://") }
    }

    private fun parseAllNodes(rawInput: String, strictTlsVerify: Boolean): List<ParsedNode> =
        decodeInputLines(rawInput).mapIndexedNotNull { idx, link ->
            parseSingleNode(link, idx + 1, strictTlsVerify)
        }

    private fun parseSingleNode(
        link: String,
        index: Int,
        strictTlsVerify: Boolean
    ): ParsedNode? {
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

        val userInfo = uri.userInfo.orEmpty()
        val displayName = uri.fragment?.takeIf { it.isNotBlank() }?.let {
            runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
        } ?: "$scheme-$index"
        val tag = "$displayName (#$index)"
        val domainHost = host.takeIf { !isIpLiteral(it) }
        val isDomain = domainHost != null

        val outbound = when (scheme) {
            "vless" -> parseVless(uri, tag, host, port, userInfo, isDomain, strictTlsVerify)
            "hy2", "hysteria2" -> parseHysteria2(uri, tag, host, port, userInfo, isDomain, strictTlsVerify)
            "tuic" -> parseTuic(uri, tag, host, port, userInfo, isDomain, strictTlsVerify)
            "trojan" -> parseTrojan(uri, tag, host, port, userInfo, isDomain, strictTlsVerify)
            "ss" -> parseShadowsocks(tag, host, port, userInfo, isDomain)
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
    ): JsonObject {
        val security = getParam(uri, "security")?.lowercase() ?: "none"
        val flow = getParam(uri, "flow").orEmpty()
        val type = getParam(uri, "type") ?: "tcp"
        val hasTls = security == "tls" || security == "reality"

        return buildJsonObject {
            put("type", "vless")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("uuid", uuid)
            put("packet_encoding", "xudp")
            applyMobileDialOptions(isDomain = isDomain, isTcpBased = true)
            if (flow == "xtls-rprx-vision" && type.equals("tcp", ignoreCase = true) && hasTls) {
                put("flow", flow)
            }
            if (hasTls) {
                put("tls", buildTlsBlock(uri, host, isReality = security == "reality", strictTlsVerify = strictTlsVerify))
            }
            buildTransportBlock(uri, type)?.let { put("transport", it) }
        }
    }

    private fun parseHysteria2(
        uri: Uri,
        tag: String,
        host: String,
        port: Int,
        password: String,
        isDomain: Boolean,
        strictTlsVerify: Boolean
    ): JsonObject {
        val obfs = getParam(uri, "obfs")?.takeIf { it.isNotBlank() && !it.equals("none", ignoreCase = true) }
        val obfsPassword = getParam(uri, "obfs-password").orEmpty()

        return buildJsonObject {
            put("type", "hysteria2")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("password", password)
            applyMobileDialOptions(isDomain = isDomain, isTcpBased = false)
            if (obfs != null) {
                putJsonObject("obfs") {
                    put("type", obfs)
                    put("password", obfsPassword)
                }
            }
            put("tls", buildTlsBlock(uri, host, isReality = false, strictTlsVerify = strictTlsVerify))
        }
    }

    private fun parseTuic(
        uri: Uri,
        tag: String,
        host: String,
        port: Int,
        userInfo: String,
        isDomain: Boolean,
        strictTlsVerify: Boolean
    ): JsonObject {
        val parts = userInfo.split(":", limit = 2)
        val uuid = parts.getOrElse(0) { "" }
        val password = parts.getOrElse(1) { "" }
        val congestion = getParam(uri, "congestion_control") ?: "bbr"
        val udpRelayMode = getParam(uri, "udp_relay_mode")?.takeIf { it.isNotBlank() } ?: "native"

        return buildJsonObject {
            put("type", "tuic")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("uuid", uuid)
            if (password.isNotEmpty()) put("password", password)
            put("congestion_control", congestion)
            put("udp_relay_mode", udpRelayMode)
            put("heartbeat", "10s")
            applyMobileDialOptions(isDomain = isDomain, isTcpBased = false)
            put("tls", buildTlsBlock(uri, host, isReality = false, strictTlsVerify = strictTlsVerify))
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
    ): JsonObject {
        val security = getParam(uri, "security")?.lowercase() ?: "tls"
        val type = getParam(uri, "type") ?: "tcp"
        return buildJsonObject {
            put("type", "trojan")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("password", password)
            applyMobileDialOptions(isDomain = isDomain, isTcpBased = true)
            if (security != "none") {
                put("tls", buildTlsBlock(uri, host, isReality = security == "reality", strictTlsVerify = strictTlsVerify))
            }
            buildTransportBlock(uri, type)?.let { put("transport", it) }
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
    ): JsonObject = buildJsonObject {
        put("type", "anytls")
        put("tag", tag)
        put("server", host)
        put("server_port", port)
        put("password", password)
        applyMobileDialOptions(isDomain = isDomain, isTcpBased = true)
        put("tls", buildTlsBlock(uri, host, isReality = false, strictTlsVerify = strictTlsVerify))
    }

    private fun parseShadowsocks(
        tag: String,
        host: String,
        port: Int,
        userInfo: String,
        isDomain: Boolean
    ): JsonObject {
        val decoded = if (userInfo.contains(":")) {
            userInfo
        } else {
            runCatching {
                String(Base64.decode(userInfo, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)
            }.getOrDefault(userInfo)
        }
        val parts = decoded.split(":", limit = 2)
        return buildJsonObject {
            put("type", "shadowsocks")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("method", parts.getOrElse(0) { "aes-256-gcm" })
            put("password", parts.getOrElse(1) { "" })
            applyMobileDialOptions(isDomain = isDomain, isTcpBased = true)
        }
    }

    private fun buildTlsBlock(
        uri: Uri,
        defaultServerName: String,
        isReality: Boolean,
        strictTlsVerify: Boolean
    ): JsonObject {
        val sni = getParam(uri, "sni")?.takeIf { it.isNotBlank() } ?: defaultServerName
        val fp = getParam(uri, "fp")?.takeIf { it.isNotBlank() } ?: "chrome"
        val alpnRaw = getParam(uri, "alpn")
        val linkRequestsInsecure = getParam(uri, "insecure") == "1" || getParam(uri, "allowInsecure") == "1"
        val insecure = !isReality && !strictTlsVerify && linkRequestsInsecure

        return buildJsonObject {
            put("enabled", true)
            put("server_name", sni)
            put("insecure", insecure)

            if (!alpnRaw.isNullOrBlank()) {
                putJsonArray("alpn") {
                    alpnRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
                }
            }

            putJsonObject("utls") {
                put("enabled", true)
                put("fingerprint", fp)
            }

            if (isReality) {
                putJsonObject("reality") {
                    put("enabled", true)
                    put("public_key", getParam(uri, "pbk").orEmpty())
                    put("short_id", getParam(uri, "sid").orEmpty())
                }
            }
        }
    }

    private fun buildTransportBlock(uri: Uri, type: String): JsonObject? = when (type.lowercase()) {
        "ws" -> buildJsonObject {
            put("type", "ws")
            put("path", getParam(uri, "path") ?: "/")
            getParam(uri, "host")?.takeIf { it.isNotBlank() }?.let { hostHeader ->
                putJsonObject("headers") { put("Host", hostHeader) }
            }
            getParam(uri, "ed")?.toIntOrNull()?.takeIf { it > 0 }?.let { ed ->
                put("max_early_data", ed)
                put("early_data_header_name", getParam(uri, "eh") ?: "Sec-WebSocket-Protocol")
            }
        }
        "grpc" -> buildJsonObject {
            put("type", "grpc")
            put("service_name", getParam(uri, "serviceName") ?: "")
        }
        "http", "h2" -> buildJsonObject {
            put("type", "http")
            put("path", getParam(uri, "path") ?: "/")
            getParam(uri, "host")?.takeIf { it.isNotBlank() }?.let { hostHeader ->
                putJsonArray("host") {
                    hostHeader.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
                }
            }
        }
        "httpupgrade" -> buildJsonObject {
            put("type", "httpupgrade")
            put("path", getParam(uri, "path") ?: "/")
            getParam(uri, "host")?.takeIf { it.isNotBlank() }?.let { put("host", it) }
        }
        else -> null
    }

    private fun getParam(uri: Uri, key: String): String? {
        val rawQuery = uri.encodedQuery ?: return null
        for (pair in rawQuery.split("&")) {
            val eqIdx = pair.indexOf('=')
            val rawKey = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            if (Uri.decode(rawKey) == key) {
                return Uri.decode(if (eqIdx >= 0) pair.substring(eqIdx + 1) else "")
            }
        }
        return null
    }

    private fun isIpLiteral(host: String): Boolean =
        ipv4Regex.matches(host) || host.contains(":")
}
