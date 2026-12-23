package com.openhand.agent.core

import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/** Normalized, validated HTTP(S) endpoint metadata used for transport enforcement and per-origin key binding. */
data class EndpointInfo(
    val scheme: String,
    val host: String,
    val port: Int,
    val originKey: String,
    val cleanBaseUrl: String,
    val isLoopback: Boolean,
    val isPrivateLanIpv4: Boolean,
    val isTransportAllowed: Boolean,
    val isKeyOptionalSelfHosted: Boolean
)

/**
 * Strict URL, origin, transport, and secret-redaction policy for OpenHand v1.0.4.
 *
 * Fixes v1.0.3 vulnerabilities:
 * - Rejects host prefix spoofing like `https://10.evil.com/v1` or `192.168.evil.com` using strict 4-octet decimal IPv4 parsing.
 * - Rejects userinfo (`@`), backslashes (`\`), trailing-dot `localhost.`, hex IPs (`0x7f000001`), and non-http(s) schemes.
 * - Enforces canonical `originKey = "$scheme://$host:$port"` so API keys never cross provider origins.
 */
object EndpointPolicy {

    private val STRICT_IPV4_REGEX = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    private val IPV6_LOOPBACK_HOSTS = setOf("::1", "[::1]")

    fun parseEndpoint(rawUrl: String): Result<EndpointInfo> {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Base URL 不能为空"))
        }
        if (trimmed.any { it == '\\' || it.isWhitespace() || it.code < 0x20 }) {
            return Result.failure(IllegalArgumentException("Base URL 包含非法空白、控制字符或反斜杠"))
        }

        val uri = runCatching { URI(trimmed) }.getOrElse {
            return Result.failure(IllegalArgumentException("Base URL 格式不合法"))
        }

        if (uri.rawQuery != null || uri.rawFragment != null) {
            return Result.failure(IllegalArgumentException("Base URL 不允许查询参数或片段"))
        }

        val scheme = uri.scheme?.lowercase()
            ?: return Result.failure(IllegalArgumentException("Base URL 缺少协议头（仅支持 https:// 或本机 http://）"))
        if (scheme != "http" && scheme != "https") {
            return Result.failure(IllegalArgumentException("不支持的协议：$scheme（仅支持 http / https）"))
        }

        val rawAuthority = uri.rawAuthority.orEmpty()
        if (rawAuthority.isEmpty() || uri.rawUserInfo != null || rawAuthority.contains('@') || rawAuthority.contains('\\')) {
            return Result.failure(IllegalArgumentException("Base URL 不允许包含 userinfo（@）或非法授权段"))
        }

        val rawHost = uri.host?.lowercase()
            ?: return Result.failure(IllegalArgumentException("Base URL 缺少有效主机名"))
        if (rawHost.endsWith('.')) {
            return Result.failure(IllegalArgumentException("Base URL 主机名不允许以句点结尾"))
        }
        if (rawHost.startsWith("0x", ignoreCase = true)) {
            return Result.failure(IllegalArgumentException("不允许十六进制 IP 写法"))
        }

        val port = when {
            uri.port == -1 -> if (scheme == "https") 443 else 80
            uri.port in 1..65535 -> uri.port
            else -> return Result.failure(IllegalArgumentException("端口号超出合法范围：${uri.port}"))
        }

        val ipv4 = parseStrictIpv4(rawHost)
        val isCleartextLoopbackHost = rawHost == "localhost" || rawHost == "127.0.0.1"
        val isLoopback = isCleartextLoopbackHost ||
            rawHost in IPV6_LOOPBACK_HOSTS ||
            (ipv4 != null && ipv4[0] == 127)

        val isPrivateLanIpv4 = ipv4 != null && (
            ipv4[0] == 10 ||
                (ipv4[0] == 192 && ipv4[1] == 168) ||
                (ipv4[0] == 172 && ipv4[1] in 16..31)
            )

        // Matches Android network_security_config.xml: plaintext HTTP is permitted ONLY on localhost / 127.0.0.1.
        val isTransportAllowed = scheme == "https" || (scheme == "http" && isCleartextLoopbackHost)

        // Self-hosted endpoints that may omit API Key: loopback http/https or strict RFC1918 private IPv4 over HTTPS.
        val isKeyOptionalSelfHosted =
            (scheme == "http" && isCleartextLoopbackHost) ||
                (scheme == "https" && (isLoopback || isPrivateLanIpv4))

        val hostForOrigin = if (rawHost.contains(':') && !rawHost.startsWith('[')) "[$rawHost]" else rawHost
        val originKey = "$scheme://$hostForOrigin:$port"
        val cleanBaseUrl = trimmed.trimEnd('/')

        return Result.success(
            EndpointInfo(
                scheme = scheme,
                host = rawHost,
                port = port,
                originKey = originKey,
                cleanBaseUrl = cleanBaseUrl,
                isLoopback = isLoopback,
                isPrivateLanIpv4 = isPrivateLanIpv4,
                isTransportAllowed = isTransportAllowed,
                isKeyOptionalSelfHosted = isKeyOptionalSelfHosted
            )
        )
    }

    fun isKeyOptionalSelfHosted(rawUrl: String): Boolean =
        parseEndpoint(rawUrl).getOrNull()?.isKeyOptionalSelfHosted == true

    fun originKeyOf(rawUrl: String): String =
        parseEndpoint(rawUrl).getOrNull()?.originKey.orEmpty()

    /** Parses ONLY strict dotted-decimal IPv4 (4 octets, 0..255 each, no leading alpha/hex/suffix labels). */
    private fun parseStrictIpv4(host: String): IntArray? {
        val m = STRICT_IPV4_REGEX.matchEntire(host) ?: return null
        val octets = IntArray(4)
        for (i in 0..3) {
            val part = m.groupValues[i + 1]
            // Reject octal-ambiguous leading zeros like 010.0.0.1 or 0177.0.0.1
            if (part.length > 1 && part.startsWith('0')) return null
            val v = part.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            octets[i] = v
        }
        return octets
    }
}

/** Pure-Kotlin per-origin API key vault enforcing strict isolation across provider domains and ports. */
class OriginKeyVault {
    private val store = ConcurrentHashMap<String, String>()

    fun putKey(baseUrl: String, apiKey: String): String? {
        val origin = EndpointPolicy.originKeyOf(baseUrl)
        if (origin.isEmpty()) return null
        val clean = apiKey.trim()
        if (clean.isEmpty()) {
            store.remove(origin)
        } else {
            store[origin] = clean
        }
        return origin
    }

    fun getKey(baseUrl: String): String {
        val origin = EndpointPolicy.originKeyOf(baseUrl)
        if (origin.isEmpty()) return ""
        return store[origin].orEmpty()
    }

    fun clearKey(baseUrl: String) {
        val origin = EndpointPolicy.originKeyOf(baseUrl)
        if (origin.isNotEmpty()) store.remove(origin)
    }

    fun clearAll() {
        store.clear()
    }

    fun storedOrigins(): Set<String> = store.keys.toSet()
}

/** Scrubs API keys and Bearer tokens from HTTP error snippets, logs, and exception messages. */
object SecretRedactor {
    private val BEARER_REGEX = Regex("(?i)(bearer\\s+)[A-Za-z0-9._\\-+/=]{6,}")
    private val SK_KEY_REGEX = Regex("\\bsk-[A-Za-z0-9_\\-]{6,}")
    private val AIZA_KEY_REGEX = Regex("\\bAIza[0-9A-Za-z_\\-]{10,}")

    fun scrub(text: String, vararg secrets: String): String {
        var out = text
        for (secret in secrets) {
            val clean = secret.trim()
            if (clean.length >= 4 && out.contains(clean)) {
                out = out.replace(clean, "[REDACTED_KEY]")
            }
        }
        out = BEARER_REGEX.replace(out) { "${it.groupValues[1]}[REDACTED_KEY]" }
        out = SK_KEY_REGEX.replace(out, "[REDACTED_KEY]")
        out = AIZA_KEY_REGEX.replace(out, "[REDACTED_KEY]")
        return out
    }
}
