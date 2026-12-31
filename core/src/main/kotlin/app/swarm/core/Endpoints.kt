package app.swarm.core

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Turns what people type or paste into a base address, or null if it can't be one. */
fun normaliseBaseUrl(typed: String): String? {
    var text = withScheme(typed.trim().trimEnd('/')) ?: return null
    text = text.removeSuffix("/chat/completions").removeSuffix("/models").trimEnd('/')
    val url = text.toHttpUrlOrNull() ?: return null
    // A key belongs in the key box, where it's encrypted, not in an address.
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) return null
    return if (url.encodedPath == "/") "$text/v1" else text
}

/** The same for a tool server, whose address is used exactly as it is. */
fun normaliseServerUrl(typed: String): String? {
    val text = withScheme(typed.trim()) ?: return null
    val url = text.toHttpUrlOrNull() ?: return null
    return text.takeIf { url.username.isEmpty() && url.password.isEmpty() && url.fragment == null }
}

internal fun withScheme(text: String): String? {
    if (text.isEmpty() || "://" in text) return text.ifEmpty { null }
    val host = text.substringBefore('/').let { if (it.startsWith("[")) it.substringBefore(']') + "]" else it.substringBefore(':') }
    return (if (isLocalHost(host)) "http://" else "https://") + text
}

/** On this very device, so the address means something else on any other. */
internal fun isThisDevice(url: String): Boolean {
    val host = url.toHttpUrlOrNull()?.host?.trim('[', ']')?.lowercase() ?: return false
    return host == "localhost" || host.endsWith(".localhost") || host == "::1" || host == "0.0.0.0" || host == "::" || Regex("127(\\.\\d+){3}").matches(host)
}

/** On this device or the home network, going by the address alone. */
fun isLocalHost(host: String): Boolean {
    val h = host.trim('[', ']').lowercase()
    if (h == "localhost" || h == "::1") return true
    val parts = h.split('.').map { it.toIntOrNull() }
    if (parts.size == 4 && parts.all { it != null && it in 0..255 }) {
        val (a, b) = parts.map { it!! }
        // 100.64.0.0/10 is what Tailscale and similar private networks use.
        return a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) ||
            (a == 169 && b == 254) || (a == 100 && b in 64..127)
    }
    if (':' in h) return h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80")
    return '.' !in h || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home.arpa") || h.endsWith(".internal")
}

/** True when chats and the key would cross the internet unencrypted. */
fun isExposed(baseUrl: String): Boolean {
    val url = baseUrl.toHttpUrlOrNull() ?: return false
    return !url.isHttps && !isLocalHost(url.host)
}

/** It runs on this device or its network, and not in the cloud. */
val Provider.home: Boolean get() = baseUrl.toHttpUrlOrNull()?.let { isLocalHost(it.host) } == true

data class ProviderPreset(val name: String, val baseUrl: String, val needsKey: Boolean, val hint: String)

val providerPresets = listOf(
    ProviderPreset("Ollama", "http://localhost:11434/v1", false, "Models on this PC. From a phone, use the PC's address instead of localhost."),
    ProviderPreset("LM Studio", "http://localhost:1234/v1", false, "Turn on the local server in LM Studio first."),
    ProviderPreset("Mesh LLM", "http://localhost:9337/v1", false, "A running Mesh LLM node on this PC."),
    ProviderPreset("OpenAI", "https://api.openai.com/v1", true, "Needs an API key. A ChatGPT plan doesn't include one."),
    ProviderPreset("Claude", "https://api.anthropic.com/v1", true, "Needs an API key from the Claude Console. A Claude plan can't be used here."),
    ProviderPreset("OpenRouter", "https://openrouter.ai/api/v1", true, "One key for models from many companies."),
)
