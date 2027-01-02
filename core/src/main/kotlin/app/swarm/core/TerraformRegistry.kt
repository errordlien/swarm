package app.swarm.core

import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/**
 * Terraform's public registry, which anyone may read. HashiCorp's own hosted
 * MCP server covers it too, but only lets in people with an HCP token. This
 * asks the registry the same questions that server does.
 */
internal class TerraformRegistry(http: OkHttpClient, private val base: HttpUrl = URL.toHttpUrl()) : BuiltIn {
    private val http = http.newBuilder().stayPut().build()

    override suspend fun open(access: String?, server: ToolServer): List<ServerTool> {
        get(url("v1", "modules") { addQueryParameter("limit", "1") })
        return TOOLS.map { it.copy(reads = true) }
    }

    override suspend fun call(access: String?, tool: String, args: JsonObject, server: ToolServer, files: ChatFiles): ToolResult = when (tool) {
        "search_modules" -> {
            val answer = get(url("v1", "modules", "search") {
                addQueryParameter("q", args.need("query"))
                addQueryParameter("limit", "15")
                args.optional("offset")?.toDoubleOrNull()?.toInt()?.takeIf { it > 0 }?.let { addQueryParameter("offset", it.toString()) }
            })
            val next = answer.obj("meta")?.text("next_offset")
            list(answer.all("modules"), "No modules found. Try other words.") { m ->
                listOfNotNull("id: ${m.text("id")}${if (m.text("verified") == "true") " [verified]" else ""}", m.text("description")?.ifBlank { null }, "Downloads: ${m.text("downloads")}, published ${m.text("published_at")?.take(10)}").joinToString("\n")
            }.let { if (next == null) it else ToolResult("${it.text}\n\n[There are more, from offset $next.]") }
        }
        "read_module" -> module(get(url("v1", "modules", *parts(args.need("id"), 3..4))), args)
        "search_provider_docs" -> providerDocs(args)
        "read_provider_doc" -> {
            val id = args.need("id").takeIf { DIGITS.matches(it) } ?: throw ChatException("The id has to be a number from search_provider_docs.")
            val doc = get(url("v2", "provider-docs", id)).obj("data")?.obj("attributes")
            piece(doc?.text("content")?.ifBlank { null } ?: "That page is empty.", args)
        }
        "search_policies" -> {
            val words = words(args.need("query"))
            val all = mutableListOf<JsonObject>()
            for (page in 1..5) {
                val answer = get(url("v2", "policies") { addQueryParameter("page[size]", "100"); addQueryParameter("page[number]", "$page"); addQueryParameter("include", "latest-version") })
                all += answer.all("data")
                if (answer.obj("meta")?.obj("pagination")?.text("next-page") == null) break
            }
            val found = all.filter { p -> p.obj("attributes")?.let { a -> words.all { "${a.text("title")} ${a.text("full-name")} ${a.text("name")}".contains(it, ignoreCase = true) } } == true }
            list(found, "No policies found. Try fewer words.") { p ->
                val about = p.obj("attributes")
                val id = p.obj("relationships")?.obj("latest-version")?.obj("links")?.text("related")?.removePrefix("/v2/policies/")
                "id: $id\n${about?.text("title") ?: about?.text("name")}\nDownloads: ${about?.text("downloads")}"
            }
        }
        "read_policy" -> {
            val id = parts(args.need("id"), 3..3)
            val answer = get(url("v2", "policies", *id) { addQueryParameter("include", "policies,policy-modules,policy-library") })
            val sums = answer.all("included").mapNotNull { one -> one.obj("attributes")?.takeIf { it.text("shasum") != null }?.let { "${one.text("type")}: ${it.text("name")}, sha256:${it.text("shasum")}" } }
            ToolResult(shorten(answer.obj("data")?.obj("attributes")?.text("readme").orEmpty() + if (sums.isEmpty()) "" else "\n\nThe source of a policy is ${url("v2", "policies", *id)}/policy/NAME.sentinel?checksum=CHECKSUM. For one of the policy-modules it's /policy-module/ instead of /policy/.\n${sums.joinToString("\n")}"))
        }
        else -> ToolResult("There's no tool called $tool.", failed = true)
    }

    private fun module(m: JsonObject, args: JsonObject): ToolResult {
        val root = m.obj("root")
        fun lines(title: String, of: List<JsonObject>, show: (JsonObject) -> String) = if (of.isEmpty()) "" else "\n\n$title\n" + of.joinToString("\n") { "- ${show(it)}" }
        fun about(it: JsonObject) = it.text("description")?.ifBlank { null }?.let { d -> ": $d" }.orEmpty()
        return piece(
            "${m.text("namespace")}/${m.text("name")}/${m.text("provider")}, version ${m.text("version")}\n${m.text("description").orEmpty()}\nCode: ${m.text("source")}" +
                lines("Inputs", root?.all("inputs").orEmpty()) { "${it.text("name")} (${it.text("type")}${if (it.text("required") == "true") ", required" else ", default ${it["default"]}"})${about(it)}" } +
                lines("Outputs", root?.all("outputs").orEmpty()) { "${it.text("name")}${about(it)}" } +
                lines("Needs providers", root?.all("provider_dependencies").orEmpty()) { "${it.text("namespace")}/${it.text("name")} ${it.text("version")}" } +
                lines("Submodules", m.all("submodules")) { it.text("path").orEmpty() } +
                lines("Examples", m.all("examples")) { it.text("path").orEmpty() } +
                root?.text("readme")?.ifBlank { null }?.let { "\n\nReadme\n$it" }.orEmpty(),
            args,
        )
    }

    private suspend fun providerDocs(args: JsonObject): ToolResult {
        val asked = args.need("provider").lowercase().split('/')
        val (owner, name) = (if (asked.size == 1) listOf("hashicorp") + asked else asked).takeIf { it.size == 2 && it.all(PART::matches) } ?: throw ChatException("The provider has to look like azurerm or cloudflare/cloudflare.")
        val version = args.optional("version")?.removePrefix("v")?.takeIf { it != "latest" }?.also { if (!PART.matches(it)) throw ChatException("The version has to look like 4.1.0.") }
        val newest = if (version == null) get(url("v1", "providers", owner, name)) else null
        val use = version ?: newest?.text("version") ?: throw ChatException("The registry didn't say which version is newest.")
        val docs = (newest?.takeIf { "docs" in it } ?: get(url("v1", "providers", owner, name, use))).all("docs").filter { it.text("language").let { l -> l == null || l == "hcl" } }
        val type = args.optional("type")?.lowercase()
        // People and models both write "azurerm_key_vault" for the page called "key_vault".
        val words = args.optional("query")?.lowercase()?.removePrefix("${name}_")?.removePrefix("${name.substringBefore('-')}_")?.let(::words).orEmpty()
        val found = docs.filter { d -> (type == null || d.text("category") == type) && words.all { "${d.text("slug")} ${d.text("title")}".contains(it, ignoreCase = true) } }
            .sortedBy { it.text("slug").orEmpty().length }
        val head = "$owner/$name version $use"
        if (found.isEmpty()) return ToolResult("$head has no page like that. Try fewer words, or leave out the type.")
        return ToolResult(shorten(head + "\n\n" + found.take(60).joinToString("\n") { "${it.text("title")} (${it.text("category")}), id: ${it.text("id")}" } + if (found.size > 60) "\n\n[${found.size - 60} more. Use more exact words.]" else ""))
    }

    private fun list(all: List<JsonObject>, none: String, show: (JsonObject) -> String) = ToolResult(if (all.isEmpty()) none else shorten(all.joinToString("\n\n", transform = show)))
    private fun words(text: String) = text.split(' ', '-', '_').filter { it.isNotBlank() }

    /** An id like `hashicorp/consul/aws`, which goes in the address, so it mustn't be able to change where that points. */
    private fun parts(id: String, count: IntRange) = id.split('/').takeIf { it.size in count && it.all(PART::matches) }?.toTypedArray() ?: throw ChatException("That isn't an id from one of these tools.")

    private fun url(vararg path: String, more: HttpUrl.Builder.() -> Unit = {}): HttpUrl = base.newBuilder().apply { path.forEach(::addPathSegment) }.apply(more).build()

    private suspend fun get(url: HttpUrl): JsonObject = http.fetch(request(url.toString(), null).header("Accept", "application/json").build(), "The Terraform registry") {
        when {
            it.isSuccessful -> parse(it.source(MAX_ANSWER).readUtf8()) as? JsonObject ?: throw ChatException("The Terraform registry's answer didn't make sense.")
            it.code == 404 -> throw ChatException("The Terraform registry doesn't have that.")
            it.code == 429 -> throw ChatException("The Terraform registry is asking Swarm to slow down. Try again in a minute.")
            else -> throw ChatException("The Terraform registry answered with error ${it.code}.")
        }
    }

    internal companion object {
        const val URL = "https://registry.terraform.io"
        private const val MAX_ANSWER = 32L * 1024 * 1024
        /** No part is only dots, which would climb out of the address. */
        private val PART = Regex("(?!\\.+$)[A-Za-z0-9._+-]{1,128}")
        private val DIGITS = Regex("\\d{1,18}")
        private val TOOLS = listOf(
            ServerTool("search_provider_docs", "Search provider docs", "Finds pages in a Terraform provider's documentation, and tells you the provider's newest version. Returns ids.", schema(
                Triple("provider", "string", "Like azurerm, or with its owner, like cloudflare/cloudflare. HashiCorp's if there's no owner."), Triple("query?", "string", "The resource or topic, like key_vault"),
                Triple("type?", "string", "One of resources, data-sources, functions, guides or overview"), Triple("version?", "string", "Like 4.1.0. Usually the newest."),
            )),
            ServerTool("read_provider_doc", "Read a provider doc", "Returns one page of a provider's documentation, with examples and arguments.", schema(Triple("id", "string", "From search_provider_docs"), START)),
            ServerTool("search_modules", "Search modules", "Searches the public Terraform registry for modules. Returns ids.", schema(Triple("query", "string", "Words to look for"), Triple("offset?", "integer", "To see more results"))),
            ServerTool("read_module", "Read a module", "Returns a module's newest version, inputs, outputs and readme, or an exact version's.", schema(Triple("id", "string", "owner/name/provider, with /version after it for an exact one"), START)),
            ServerTool("search_policies", "Search policies", "Searches the public registry's Sentinel policy sets. Returns ids.", schema(Triple("query", "string", "Words to look for, like CIS or AWS"))),
            ServerTool("read_policy", "Read a policy", "Returns a policy set's readme, and the names and checksums to use it with.", schema(Triple("id", "string", "From search_policies"))),
        )
    }
}
