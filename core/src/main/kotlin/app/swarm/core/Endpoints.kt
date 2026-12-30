package app.swarm.core

import java.net.URI

/** Turns what people type or paste into a base address, or null if it can't be one. */
fun normaliseBaseUrl(typed: String): String? {
    var text = typed.trim().trimEnd('/')
    if (text.isEmpty()) return null
    if ("://" !in text) {
        val host = text.substringBefore('/').let { if (it.startsWith("[")) it.substringBefore(']') + "]" else it.substringBefore(':') }
        text = (if (isLocalHost(host)) "http://" else "https://") + text
    }
    text = text.removeSuffix("/chat/completions").removeSuffix("/models").trimEnd('/')
    val uri = runCatching { URI(text) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
    // A key belongs in the key box, where it's encrypted, not in an address.
    if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
    return if (uri.rawPath.isNullOrEmpty()) "$text/v1" else text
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
    val uri = runCatching { URI(baseUrl) }.getOrNull() ?: return false
    return uri.scheme.equals("http", ignoreCase = true) && !isLocalHost(uri.host.orEmpty())
}

data class ProviderPreset(val name: String, val baseUrl: String, val needsKey: Boolean, val hint: String)

val providerPresets = listOf(
    ProviderPreset("Ollama", "http://localhost:11434/v1", false, "Models on this PC. From a phone, use the PC's address instead of localhost."),
    ProviderPreset("LM Studio", "http://localhost:1234/v1", false, "Turn on the local server in LM Studio first."),
    ProviderPreset("Mesh LLM", "http://localhost:9337/v1", false, "A running Mesh LLM node on this PC."),
    ProviderPreset("OpenAI", "https://api.openai.com/v1", true, "Needs an API key. A ChatGPT plan doesn't include one."),
    ProviderPreset("Claude", "https://api.anthropic.com/v1", true, "Needs an API key from the Claude Console. A Claude plan can't be used here."),
    ProviderPreset("OpenRouter", "https://openrouter.ai/api/v1", true, "One key for models from many companies."),
)
