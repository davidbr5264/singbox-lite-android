package com.example.singboxlite.config

import android.net.Uri
import android.util.Base64
import kotlinx.serialization.json.*
import java.net.URLDecoder

object ConfigGenerator {

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    /**
     * Parses one or more newline-separated share links (or a Base64 subscription payload)
     * and generates a complete sing-box 1.15+ Android config.json string.
     */
    fun buildConfigFromInput(rawInput: String): String {
        val lines = decodeInputLines(rawInput)
        val outbounds = mutableListOf<JsonObject>()
        val proxyTags = mutableListOf<String>()

        lines.forEachIndexed { index, link ->
            val parsed = parseShareLink(link, index + 1)
            if (parsed != null) {
                outbounds.add(parsed)
                proxyTags.add(parsed["tag"]!!.jsonPrimitive.content)
            }
        }

        require(outbounds.isNotEmpty()) {
            "No valid vless, hy2, tuic, trojan, or ss links found."
        }

        val mainOutbounds = mutableListOf<String>()
        if (proxyTags.size > 1) {
            outbounds.add(
                buildJsonObject {
                    put("type", "urltest")
                    put("tag", "auto")
                    putJsonArray("outbounds") { proxyTags.forEach { add(it) } }
                    put("url", "https://www.gstatic.com/generate_204")
                    put("interval", "3m")
                    put("tolerance", 50)
                }
            )
            mainOutbounds.add("auto")
        }
        mainOutbounds.addAll(proxyTags)

        val selectorOutbound = buildJsonObject {
            put("type", "selector")
            put("tag", "proxy")
            putJsonArray("outbounds") { mainOutbounds.forEach { add(it) } }
            put("default", mainOutbounds.first())
        }

        val allOutbounds = buildJsonArray {
            add(selectorOutbound)
            outbounds.forEach { add(it) }
            add(buildJsonObject {
                put("type", "direct")
                put("tag", "direct")
            })
        }

        val rootConfig = buildJsonObject {
            putJsonObject("log") {
                put("level", "info")
                put("timestamp", true)
            }

            putJsonObject("dns") {
                putJsonArray("servers") {
                    add(buildJsonObject {
                        put("tag", "remote_dns")
                        put("type", "https")
                        put("server", "1.1.1.1")
                        put("detour", "proxy")
                    })
                    add(buildJsonObject {
                        put("tag", "direct_dns")
                        put("type", "local")
                    })
                }
                putJsonArray("rules") {
                    add(buildJsonObject {
                        putJsonArray("rule_set") { add("geosite-cn") }
                        put("server", "direct_dns")
                    })
                }
                put("final", "remote_dns")
                put("strategy", "prefer_ipv4")
            }

            putJsonArray("inbounds") {
                add(buildJsonObject {
                    put("type", "tun")
                    put("tag", "tun-in")
                    putJsonArray("address") {
                        add("172.19.0.1/30")
                        add("fdfe:dcba:9876::1/126")
                    }
                    put("mtu", 9000)
                    put("auto_route", true)
                    put("strict_route", true)
                })
            }

            put("outbounds", allOutbounds)

            putJsonObject("route") {
                put("auto_detect_interface", true)
                put("default_domain_resolver", "direct_dns")
                putJsonArray("rules") {
                    add(buildJsonObject {
                        put("action", "sniff")
                    })
                    add(buildJsonObject {
                        put("protocol", "dns")
                        put("action", "hijack-dns")
                    })
                    add(buildJsonObject {
                        put("ip_is_private", true)
                        put("outbound", "direct")
                    })
                    add(buildJsonObject {
                        putJsonArray("rule_set") {
                            add("geosite-cn")
                            add("geoip-cn")
                        }
                        put("outbound", "direct")
                    })
                }
                putJsonArray("rule_set") {
                    add(remoteRuleSet("geosite-cn", "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/geosite-cn.srs"))
                    add(remoteRuleSet("geoip-cn", "https://raw.githubusercontent.com/SagerNet/sing-geoip/rule-set/geoip-cn.srs"))
                }
                put("final", "proxy")
            }

            putJsonObject("experimental") {
                putJsonObject("cache_file") {
                    put("enabled", true)
                }
            }
        }

        return prettyJson.encodeToString(JsonObject.serializer(), rootConfig)
    }

    private fun decodeInputLines(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()

        val expanded = if (!trimmed.contains("://")) {
            try {
                val decoded = Base64.decode(trimmed, Base64.DEFAULT or Base64.NO_WRAP)
                String(decoded, Charsets.UTF_8)
            } catch (_: Exception) {
                trimmed
            }
        } else {
            trimmed
        }

        return expanded.lines()
            .map { it.trim() }
            .filter { it.contains("://") }
    }

    private fun parseShareLink(link: String, index: Int): JsonObject? {
        val uri = Uri.parse(link)
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host ?: return null
        val port = if (uri.port != -1) uri.port else return null
        val userInfo = uri.userInfo ?: ""
        val rawFragment = uri.fragment?.takeIf { it.isNotBlank() }?.let {
            runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
        } ?: "$scheme-$index"
        val tag = "$rawFragment (#$index)"

        return when (scheme) {
            "vless" -> parseVless(uri, tag, host, port, userInfo)
            "hy2", "hysteria2" -> parseHysteria2(uri, tag, host, port, userInfo)
            "tuic" -> parseTuic(uri, tag, host, port, userInfo)
            "trojan" -> parseTrojan(uri, tag, host, port, userInfo)
            "ss" -> parseShadowsocks(tag, host, port, userInfo)
            else -> null
        }
    }

    private fun parseVless(uri: Uri, tag: String, host: String, port: Int, uuid: String): JsonObject {
        val security = uri.getQueryParameter("security") ?: "none"
        val flow = uri.getQueryParameter("flow").orEmpty()
        val type = uri.getQueryParameter("type") ?: "tcp"

        return buildJsonObject {
            put("type", "vless")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("uuid", uuid)
            if (flow.isNotEmpty()) put("flow", flow)

            if (security == "tls" || security == "reality") {
                put("tls", buildTlsBlock(uri, host, isReality = (security == "reality")))
            }
            buildTransportBlock(uri, type)?.let { put("transport", it) }
        }
    }

    private fun parseHysteria2(uri: Uri, tag: String, host: String, port: Int, password: String): JsonObject {
        val obfs = uri.getQueryParameter("obfs")
        val obfsPassword = uri.getQueryParameter("obfs-password").orEmpty()

        return buildJsonObject {
            put("type", "hysteria2")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("password", password)
            if (!obfs.isNullOrEmpty()) {
                putJsonObject("obfs") {
                    put("type", obfs)
                    put("password", obfsPassword)
                }
            }
            put("tls", buildTlsBlock(uri, host, isReality = false, forceTls = true))
        }
    }

    private fun parseTuic(uri: Uri, tag: String, host: String, port: Int, userInfo: String): JsonObject {
        val parts = userInfo.split(":", limit = 2)
        val uuid = parts.getOrElse(0) { "" }
        val password = parts.getOrElse(1) { "" }
        val congestion = uri.getQueryParameter("congestion_control") ?: "bbr"

        return buildJsonObject {
            put("type", "tuic")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("uuid", uuid)
            put("password", password)
            put("congestion_control", congestion)
            put("tls", buildTlsBlock(uri, host, isReality = false, forceTls = true))
        }
    }

    private fun parseTrojan(uri: Uri, tag: String, host: String, port: Int, password: String): JsonObject {
        val type = uri.getQueryParameter("type") ?: "tcp"
        return buildJsonObject {
            put("type", "trojan")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("password", password)
            put("tls", buildTlsBlock(uri, host, isReality = false, forceTls = true))
            buildTransportBlock(uri, type)?.let { put("transport", it) }
        }
    }

    private fun parseShadowsocks(tag: String, host: String, port: Int, userInfo: String): JsonObject {
        val decoded = if (userInfo.contains(":")) {
            userInfo
        } else {
            String(Base64.decode(userInfo, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
        }
        val parts = decoded.split(":", limit = 2)
        return buildJsonObject {
            put("type", "shadowsocks")
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            put("method", parts.getOrElse(0) { "aes-256-gcm" })
            put("password", parts.getOrElse(1) { "" })
        }
    }

    private fun buildTlsBlock(
        uri: Uri,
        defaultServerName: String,
        isReality: Boolean,
        forceTls: Boolean = true
    ): JsonObject {
        val sni = uri.getQueryParameter("sni")?.takeIf { it.isNotBlank() } ?: defaultServerName
        val fp = uri.getQueryParameter("fp")?.takeIf { it.isNotBlank() } ?: "chrome"
        val alpnRaw = uri.getQueryParameter("alpn")
        val insecure = uri.getQueryParameter("insecure") == "1" || uri.getQueryParameter("allowInsecure") == "1"

        return buildJsonObject {
            put("enabled", forceTls)
            put("server_name", sni)
            if (insecure) put("insecure", true)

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
                val pbk = uri.getQueryParameter("pbk").orEmpty()
                val sid = uri.getQueryParameter("sid").orEmpty()
                putJsonObject("reality") {
                    put("enabled", true)
                    put("public_key", pbk)
                    put("short_id", sid)
                }
            }
        }
    }

    private fun buildTransportBlock(uri: Uri, type: String): JsonObject? {
        return when (type.lowercase()) {
            "ws" -> buildJsonObject {
                put("type", "ws")
                put("path", uri.getQueryParameter("path") ?: "/")
                uri.getQueryParameter("host")?.takeIf { it.isNotBlank() }?.let { hostHeader ->
                    putJsonObject("headers") { put("Host", hostHeader) }
                }
            }
            "grpc" -> buildJsonObject {
                put("type", "grpc")
                put("service_name", uri.getQueryParameter("serviceName") ?: "")
            }
            "httpupgrade" -> buildJsonObject {
                put("type", "httpupgrade")
                put("path", uri.getQueryParameter("path") ?: "/")
                uri.getQueryParameter("host")?.takeIf { it.isNotBlank() }?.let { hostHeader ->
                    put("host", hostHeader)
                }
            }
            else -> null
        }
    }

    private fun remoteRuleSet(tag: String, url: String): JsonObject = buildJsonObject {
        put("tag", tag)
        put("type", "remote")
        put("format", "binary")
        put("url", url)
        put("download_detour", "proxy")
    }
}
