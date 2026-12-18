package com.gameagent.assistant.core.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress

/**
 * Thrown when a cleartext (`http://` or `ws://`) request or configuration targets a non-private
 * (public internet) host. Enforces zero-bypass Fail-Loud network security.
 */
class PrivateNetworkPolicyException(
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

/**
 * Controlled cleartext policy for Android 9+ local & LAN endpoints:
 * - Encrypted `https://` and `wss://` endpoints are always allowed.
 * - Cleartext `http://` and `ws://` endpoints are ONLY permitted for:
 *   - RFC1918 private IPv4 ranges (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`)
 *   - CGNAT / Tailscale virtual LAN (`100.64.0.0/10`, i.e. `100.64.x.x`..`100.127.x.x`)
 *   - Loopback (`127.0.0.1` / `127.0.0.0/8`, `::1`, `localhost`)
 *   - `.local` mDNS LAN hostnames
 * - Any cleartext connection to a public domain or public IP is immediately blocked Fail-Loud.
 */
object PrivateNetworkPolicy {

    fun validateUrlError(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return "接口地址不能为空。"
        }
        val lower = trimmed.lowercase()
        val isHttps = lower.startsWith("https://")
        val isHttp = lower.startsWith("http://")
        val isWss = lower.startsWith("wss://")
        val isWs = lower.startsWith("ws://")
        if (!isHttps && !isHttp && !isWss && !isWs) {
            return "接口地址格式无效，必须以 http://、https://、ws:// 或 wss:// 开头。"
        }
        if (isHttps || isWss) {
            return null
        }

        val normalizedForParse = when {
            isWs -> "http://" + trimmed.substring(5)
            else -> trimmed
        }
        val parsed = normalizedForParse.toHttpUrlOrNull()
            ?: return "接口地址格式不合法，请检查后重试。"
        if (!isAllowedCleartextHost(parsed.host)) {
            return buildBlockedMessage(trimmed, parsed.host)
        }
        return null
    }

    fun validateUrlOrThrow(rawUrl: String) {
        val error = validateUrlError(rawUrl)
        if (error != null) {
            throw PrivateNetworkPolicyException(error)
        }
    }

    fun requireAllowedUrl(rawUrl: String) {
        validateUrlOrThrow(rawUrl)
    }

    fun requireAllowedUrl(url: HttpUrl) {
        val scheme = url.scheme.lowercase()
        if (scheme == "https") return
        if (scheme != "http" || !isAllowedCleartextHost(url.host)) {
            throw PrivateNetworkPolicyException(buildBlockedMessage(url.toString(), url.host))
        }
    }

    fun isPrivateOrLoopbackEndpoint(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase()
        val normalized = when {
            lower.startsWith("http://") || lower.startsWith("https://") -> trimmed
            lower.startsWith("ws://") -> "http://" + trimmed.substring(5)
            lower.startsWith("wss://") -> "https://" + trimmed.substring(6)
            else -> return false
        }
        val parsed = normalized.toHttpUrlOrNull() ?: return false
        return isAllowedCleartextHost(parsed.host)
    }

    fun isEndpointKeyOptional(rawUrl: String): Boolean =
        validateUrlError(rawUrl) == null && isPrivateOrLoopbackEndpoint(rawUrl)

    private val systemLoopbackHostAliases: Set<String> by lazy {
        val aliases = linkedSetOf<String>()
        runCatching {
            val lb = InetAddress.getLoopbackAddress()
            aliases += lb.hostName.lowercase()
            aliases += lb.canonicalHostName.lowercase()
        }
        runCatching {
            val localhost = InetAddress.getByName("localhost")
            aliases += localhost.hostName.lowercase()
            aliases += localhost.canonicalHostName.lowercase()
        }
        aliases.filter { it.isNotBlank() && it != "127.0.0.1" }.toSet()
    }

    fun isAllowedCleartextHost(rawHost: String): Boolean {
        val host = rawHost.trim().trimEnd('.').removePrefix("[").removeSuffix("]").lowercase()
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1" || host in systemLoopbackHostAliases) {
            return true
        }
        if (host.endsWith(".local") && host.length > ".local".length) {
            val labelPart = host.removeSuffix(".local")
            if (labelPart.isNotEmpty() && !labelPart.startsWith(".")) {
                return true
            }
        }
        val octets = parseIpv4Octets(host) ?: return false
        val a = octets[0]
        val b = octets[1]
        return when {
            a == 127 -> true // 127.0.0.0/8 loopback
            a == 10 -> true // 10.0.0.0/8 private
            a == 100 && b in 64..127 -> true // 100.64.0.0/10 shared/CGNAT & mesh LAN
            a == 172 && b in 16..31 -> true // 172.16.0.0/12 private
            a == 192 && b == 168 -> true // 192.168.0.0/16 private
            else -> false
        }
    }

    private fun parseIpv4Octets(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val seg = parts[i]
            if (seg.isEmpty() || seg.length > 3 || !seg.all { it in '0'..'9' }) {
                return null
            }
            if (seg.length > 1 && seg.startsWith('0')) {
                return null
            }
            val value = seg.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            octets[i] = value
        }
        return octets
    }

    private fun buildBlockedMessage(url: String, host: String): String =
        "出于传输安全限制，公网地址（$host）必须使用加密的 https:// 或 wss://，" +
            "仅本机与局域网内网地址允许使用明文连接：$url"
}

/**
 * OkHttp interceptor enforcing [PrivateNetworkPolicy] on both initial requests and
 * any HTTP redirect targets before any cleartext public connection can proceed.
 */
class PrivateNetworkCleartextInterceptor(
    private val maxRedirects: Int = DEFAULT_MAX_REDIRECTS
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        var currentRequest = chain.request()
        PrivateNetworkPolicy.requireAllowedUrl(currentRequest.url)

        var response = chain.proceed(currentRequest)
        var redirectCount = 0
        while (response.isRedirect && redirectCount < maxRedirects) {
            val location = response.header("Location")?.trim().orEmpty()
            if (location.isEmpty()) break
            val prevUrl = currentRequest.url
            val nextUrl = prevUrl.resolve(location)
                ?: throw PrivateNetworkPolicyException("重定向目标地址无效：$location")
            PrivateNetworkPolicy.requireAllowedUrl(nextUrl)

            val statusCode = response.code
            response.close()
            redirectCount++

            val nextBuilder = currentRequest.newBuilder().url(nextUrl)
            val isCrossOrigin = nextUrl.scheme != prevUrl.scheme ||
                nextUrl.host != prevUrl.host ||
                nextUrl.port != prevUrl.port
            if (isCrossOrigin) {
                nextBuilder.removeHeader("Authorization")
                nextBuilder.removeHeader("Cookie")
            }

            val prevMethod = currentRequest.method
            val shouldSwitchToGet = when (statusCode) {
                307, 308 -> false
                303 -> prevMethod != "GET" && prevMethod != "HEAD"
                else -> prevMethod == "POST"
            }
            if (statusCode == 307 || statusCode == 308) {
                nextBuilder.method(prevMethod, currentRequest.body)
            } else if (shouldSwitchToGet) {
                nextBuilder.method("GET", null)
                nextBuilder.removeHeader("Transfer-Encoding")
                nextBuilder.removeHeader("Content-Length")
                nextBuilder.removeHeader("Content-Type")
            }

            currentRequest = nextBuilder.build()
            PrivateNetworkPolicy.requireAllowedUrl(currentRequest.url)
            response = chain.proceed(currentRequest)
        }
        return response
    }

    companion object {
        const val DEFAULT_MAX_REDIRECTS = 5
    }
}
