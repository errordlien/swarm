package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Which sites on the internet some code may reach. The model names them, by
 * themselves or as a group, and the person says yes to exactly those.
 */
internal object Sites {
    /** What the usual tools download from. */
    private val GROUPS = mapOf(
        // The Gallery sends some downloads on to its own storage.
        "powershell" to listOf("www.powershellgallery.com", "cdn.powershellgallery.com", "devopsgallerystorage.blob.core.windows.net"),
        "terraform" to listOf("registry.terraform.io", "releases.hashicorp.com"),
        "python" to listOf("pypi.org", "files.pythonhosted.org"),
        "npm" to listOf("registry.npmjs.org"),
        "github" to listOf("github.com", "api.github.com", "codeload.github.com", "raw.githubusercontent.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com"),
    )
    /** Where packages come from. Sending something there takes an account, which [SENDS] looks for. */
    private val PACKAGES = listOf("powershell", "terraform", "python", "npm").flatMap { GROUPS.getValue(it) }.toSet()
    private val SENDS = Regex("publish|upload|authorization|auth_?token|api_?-?key|password|secret|bearer|\\bput\\b|\\bpost\\b|twine", RegexOption.IGNORE_CASE)
    private val NAME = Regex("([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]*[a-z0-9]")
    private const val MOST = 40

    /** The sites a call names, sorted, so the same ones always read the same. Null if some of it isn't a site. */
    fun of(arguments: JsonObject): List<String>? {
        val typed = arguments["sites"].let { if (it is JsonPrimitive && parse(it.content) !is JsonArray) it.content.split(Regex("[,\\s]+")).map(::JsonPrimitive) else arguments.list("sites") }
        val names = typed.flatMap { one ->
            // As models tend to write them.
            val name = (one as? JsonPrimitive)?.content?.trim()?.lowercase()?.removePrefix("https://")?.removeSuffix("/") ?: return null
            if (name.isEmpty() || name == "null") emptyList() else GROUPS[name] ?: listOf(name)
        }.distinct().sorted()
        return names.takeIf { it.size <= MOST && it.all { name -> name.length <= 253 && NAME.matches(name) } }
    }

    /** Whether [code] only needs [sites] to install something. Not airtight: it's there to notice code that plainly does more. */
    fun onlyPackages(sites: List<String>, code: String) = sites.all { it in PACKAGES } && !SENDS.containsMatchIn(code)

    const val SCHEMA = """
"sites":{"type":"array","items":{"type":"string"},"description":"What the code may reach on the internet. Leave it out unless the code needs it, and then name only what it needs. These cover the usual downloads: powershell (the PowerShell Gallery), terraform (the registry and HashiCorp's providers), python (PyPI), npm, github. Or a site's exact name, like management.azure.com. The person is asked first, unless it's only to install packages."},"""

    const val ABOUT = """The code has no internet, unless you name what it needs in sites. The person is asked about any that packages don't come from. It then reaches those sites over http and https and nothing else, never the person's own network. Installed modules, packages and Terraform providers last for that one run, so install and use them in the same run: Install-PSResource NAME -TrustRepository, terraform init, pip install, npm install. Give such runs enough seconds."""

    /** For the person to read before they say yes. */
    fun question(sites: List<String>) = "This code can reach ${sites.joinToString()}. It can also send them what it's been given: its own text, the files it uses, and what's in this chat's working folder."
}
