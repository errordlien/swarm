package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** Something in the person's password manager, without anything secret. This is all a model gets to know. */
class VaultItem(
    /** What it goes by in a chat. The manager's own ids are so long that models get them wrong. */
    val id: String,
    val title: String,
    val vault: String,
    val login: Boolean,
    /** Who signs in and where, if the manager says so in its list. */
    val user: String?,
    val sites: List<String>,
)

/** A login, opened. Never put this in a message, a log or anything that's saved. */
class OpenLogin(val title: String, val user: String?, val password: String?, val sites: List<String>, val hasCode: Boolean) {
    override fun toString() = "OpenLogin"
}

/** A password manager. Each time something is opened it's told why, for its own log. */
interface PasswordManager {
    val name: String
    /** Signs in with what the person gave, and gives how many entries it can see. Throws a ChatException with what's wrong. */
    suspend fun check(token: String, say: (String) -> Unit): Int
    suspend fun items(token: String, fresh: Boolean = false): List<VaultItem>
    suspend fun login(token: String, item: VaultItem, why: String): OpenLogin
    suspend fun code(token: String, item: VaultItem, why: String): String?
    /** One field, by its name there. */
    suspend fun field(token: String, item: VaultItem, field: String, why: String): String
    /** What an address the person wrote, starting with [scheme], stands for. */
    suspend fun read(token: String, address: String, why: String): String
    val scheme: String
    /** Signs out and leaves nothing on the disk. */
    suspend fun close()
}

/**
 * What has come out of the password manager, to be taken out again of anything a
 * model is about to read. That's for accidents, like a program that prints its
 * settings. A command that's out to give a secret away can write it in some way
 * nobody would recognise, which is why each one asks.
 */
internal class Veil(private val now: () -> Long = System::currentTimeMillis) {
    private class Hidden(val text: String, val until: Long)
    @Volatile private var all: List<Hidden> = emptyList()

    /** [forMs] is for codes that soon mean nothing. */
    @Synchronized
    fun add(secret: String, forMs: Long? = null) {
        val until = forMs?.let { now() + it } ?: Long.MAX_VALUE
        // A program may print only some lines of a key.
        val parts = listOf(secret, secret.trim()) + secret.lines().map { it.trim() }.filter { '\n' in secret && it.length >= 12 && !it.startsWith("-----") }
        val forms = parts.filter { it.length >= LEAST }.flatMap(::forms).distinct()
        val kept = all.filter { it.until > now() && it.text !in forms }
        all = (kept + forms.map { Hidden(it, until) }).takeLast(MOST).sortedByDescending { it.text.length }
    }

    private fun forms(text: String): List<String> {
        val bytes = text.encodeToByteArray()
        val url = URLEncoder.encode(text, "UTF-8")
        val json = JsonPrimitive(text).toString().removeSurrounding("\"")
        return listOf(
            text, json, JsonPrimitive(json).toString().removeSurrounding("\""), url, url.replace("+", "%20"),
            text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;"),
            Base64.getEncoder().encodeToString(bytes), Base64.getEncoder().withoutPadding().encodeToString(bytes), Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
            bytes.joinToString("") { "%02x".format(it) },
        ).filter { it.length >= LEAST }
    }

    fun hide(text: String): String {
        val now = now()
        var out = text
        for (one in all) if (one.until > now && one.text in out) out = out.replace(one.text, MARK)
        return out
    }

    /** The longest thing it hides. Text that was cut may have part of one at the cut. */
    val longest: Int get() = all.firstOrNull()?.text?.length ?: 0

    fun hide(value: JsonElement): JsonElement = if (all.isEmpty()) value else when (value) {
        is JsonObject -> JsonObject(value.mapValues { hide(it.value) })
        is JsonArray -> JsonArray(value.map(::hide))
        // Pictures are long, and letters that happen to match there mean nothing.
        is JsonPrimitive -> if (!value.isString || value.content.startsWith("data:")) value else hide(value.content).let { if (it == value.content) value else JsonPrimitive(it) }
    }

    fun hide(value: JsonObject): JsonObject = hide(value as JsonElement) as JsonObject

    companion object {
        const val MARK = "[hidden by Swarm: from the password manager]"
        /** Anything shorter would turn up in ordinary text. */
        const val LEAST = 4
        private const val MOST = 2_000
    }
}

/** The person's password manager as the tools use it. [token] is null while none is connected. */
internal class Vault(private val manager: PasswordManager, private val token: () -> String?, val veil: Veil = Veil()) {
    val name get() = manager.name
    val on: Boolean get() = token() != null

    private fun token0() = token() ?: throw ChatException("${manager.name} isn't connected on this device.")
    @Volatile private var known: Map<String, VaultItem> = emptyMap()

    suspend fun items(fresh: Boolean = false) = manager.items(token0(), fresh).also { all -> known = all.associateBy { it.id } }

    /** What was listed under [id], for the person to read. */
    fun named(id: String): VaultItem? = known[id.trim()]

    suspend fun item(id: String): VaultItem = items().firstOrNull { it.id == id.trim() } ?: items(fresh = true).firstOrNull { it.id == id.trim() }
        ?: throw ChatException("There's nothing with the id \"${visible(id).take(80)}\" in ${manager.name}. Use $FIND to get the right one.")

    suspend fun login(item: VaultItem, why: String): OpenLogin = manager.login(token0(), item, reason(why)).also { it.password?.let(veil::add) }

    suspend fun code(item: VaultItem, why: String): String? = manager.code(token0(), item, reason(why))?.also { veil.add(it, CODE_MS) }

    suspend fun field(item: VaultItem, field: String, why: String): String = known(manager.field(token0(), item, field, reason(why)), "${item.title}, $field")

    /** [key] itself, or what it stands for if the person wrote an address in their password manager instead of a key. */
    suspend fun real(key: String?, why: String): String? {
        if (key == null || !key.startsWith(manager.scheme)) return key
        return known(manager.read(token0(), key, reason(why)), key)
    }

    fun stands(key: String?) = key?.startsWith(manager.scheme) == true

    private fun known(secret: String, what: String): String {
        if (secret.length < Veil.LEAST) throw ChatException("${visible(what).take(200)} is empty, or too short to keep out of the chat, so it wasn't used.")
        veil.add(secret)
        return secret
    }

    private fun reason(why: String) = visible("Swarm: $why").replace('\n', ' ').take(300)

    /** Tells the model which logins there are, and nothing that's secret. */
    fun findTool() = Tool(
        FIND, "Look in $name",
        "Lists what's in the person's password manager by name, with the id of each. It never shows a password, and neither can you: Swarm puts them where they're needed. Search by the name of the site or service, like \"github\".",
        schema(Triple("search", "string", "Part of a name, site or username")), asks = false, extra = true,
    ) { args ->
        val words = args.text("search").orEmpty().lowercase().split(Regex("[\\s/]+")).map { it.removePrefix("www.") }.filter { it.isNotEmpty() && it != "https:" && it != "http:" }
        if (words.isEmpty()) return@Tool ToolResult("Say what to look for.", failed = true)
        val all = items()
        fun text(item: VaultItem) = (listOf(item.title, item.user.orEmpty()) + item.sites).joinToString(" ").lowercase()
        // "github.com" should find what's only called "GitHub".
        val found = all.filter { item -> words.all { it in text(item) } }.ifEmpty { all.filter { item -> words.any { word -> word in text(item) || (word.toUrl()?.topPrivateDomain()?.substringBefore('.')?.let { it.length > 2 && it in text(item) } == true) } } }
        if (found.isEmpty()) return@Tool ToolResult("Nothing in $name goes by that name, among what Swarm may see. The person decides which vaults that is.")
        ToolResult(found.take(MOST_FOUND).joinToString("\n") { item ->
            "- ${visible(item.title).take(100)} (id ${item.id}, ${if (item.login) "login" else "other"}, in ${visible(item.vault).take(60)})" + listOfNotNull(item.user?.let(::visible), item.sites.joinToString { visible(it) }.ifEmpty { null }).joinToString("") { ", ${it.take(200)}" }
        } + if (found.size > MOST_FOUND) "\nThere are ${found.size - MOST_FOUND} more. Search for something narrower." else "")
    }

    companion object {
        const val FIND = "find_login"
        const val ODD = "The secrets have to be lines like GITHUB_TOKEN=3f2a91c0de/password, with an id from $FIND."
        private const val MOST_FOUND = 30
        /** As long as a site would still take it, with some room. */
        private const val CODE_MS = 5 * 60_000L
    }
}

/** The part of a browser that secrets need. [spot] is what the browser calls an element when it describes a page. */
internal interface SecretFields {
    /** Scheme, host and port of what holds this element, from the browser itself and not from the page. */
    suspend fun originOf(spot: String): String
    /** Types [value] there, unless it isn't at [origin] any more. */
    suspend fun fillSecret(spot: String, value: String, origin: String)
    /** Whether whoever runs the server could look over its shoulder. */
    val onServer: Boolean
    /** Which [BrowserPlace] it's in, for the person to look in on. */
    val place: String? get() = null
}

/** The tab a chat has. Each step waits while the person uses it themselves. */
internal class TabFields(private val browsing: Browsing, private val chat: String) : SecretFields {
    override suspend fun originOf(spot: String): String {
        var origin = ""
        browsing.on(chat) { tab -> origin = tab.originOf(spot); "" }
        return origin
    }
    override suspend fun fillSecret(spot: String, value: String, origin: String) { browsing.on(chat) { tab -> tab.fillSecret(spot, value, origin); "" } }
    override val onServer get() = browsing.place(chat) == BrowserPlace.HONEYCOMB
    override val place get() = browsing.place(chat)
}

internal const val FILL_LOGIN = "fill_login"

/** Signs in on a page the browser has open, without the model seeing anything but that it worked. */
internal fun fillLoginTool(vault: Vault, browser: SecretFields): Tool {
    fun spots(args: JsonObject) = FIELDS.mapNotNull { name -> args.text(name)?.trim()?.ifEmpty { null }?.let { name to it } }
    /** Where all of them are, by what the browser says. */
    suspend fun place(args: JsonObject): HttpUrl {
        val all = spots(args).map { browser.originOf(it.second) }.distinct()
        if (all.isEmpty()) throw ChatException("Say which fields to fill in.")
        return all.singleOrNull()?.toHttpUrlOrNull() ?: throw ChatException("Those fields aren't all on the same web page.")
    }
    /** The page can move on while the person is deciding. */
    val asked = ConcurrentHashMap<JsonObject, String>()
    fun origin(url: HttpUrl) = "${url.scheme}://${url.host}" + if (url.port == HttpUrl.defaultPort(url.scheme)) "" else ":${url.port}"
    return Tool(
        FILL_LOGIN, "Fill in a login",
        "Fills in a login from ${vault.name} on the page that's open in the browser. Give the login's id from ${Vault.FIND}, and the numbers of the fields to fill, private ones too. Use this to sign in when there's a login for the site, and $HAND_OVER only when there isn't or the site wants something else. Swarm types the values itself and never shows them to you. It only works on the site the login was saved for. It doesn't press any button: do that yourself afterwards. Some sites ask for the username first, and the password or code on the next page, so call this again there.",
        schema(Triple("login", "string", "The login's id"), Triple("username?", "string", "The number in [ ] in front of the field for the username or email"), Triple("password?", "string", "The number in [ ] in front of the field for the password"), Triple("code?", "string", "The number in [ ] in front of the field for the one-time code")),
        doubt = { args, _ ->
            val item = vault.item(args.text("login").orEmpty())
            val site = origin(place(args))
            asked[args] = site
            val why = "\"${visible(item.title).take(100)}\" from ${vault.name} would be filled in at $site." + if (browser.onServer) " This browser is on your server, so whoever runs that could see it." else ""
            Doubt(why, covers = listOf("${item.id} $site"), always = "Allow this login on this site in this chat")
        },
        // Without a page to go by, "always" stands for nothing else than this.
        covers = { "nothing" },
        browser = { browser.place },
        about = { args -> vault.named(args.text("login").orEmpty())?.let { visible(it.title).take(100) } },
    ) { args ->
        val item = vault.item(args.text("login").orEmpty())
        val page = place(args)
        val site = origin(page)
        if (asked.remove(args) != site) return@Tool ToolResult("Nothing was filled in, because the page changed in the meantime. Look at it again.", failed = true)
        val login = vault.login(item, "sign in to ${page.host}")
        if (!fits(login.sites, page)) return@Tool ToolResult(
            "Nothing was filled in. \"${visible(login.title)}\" " + (if (login.sites.isEmpty()) "has no website saved with it" else "is saved for ${login.sites.take(5).joinToString { visible(it).take(100) }}") + ", and this page is $site. Check that it's the right page. If it is, the person can add the address to the login in ${vault.name}. Don't look for another way in.", failed = true,
        )
        val values = spots(args).map { (name, spot) ->
            val value = when (name) {
                "username" -> login.user
                "password" -> login.password
                else -> if (login.hasCode) vault.code(item, "sign in to ${page.host}") else null
            } ?: return@Tool ToolResult("Nothing was filled in, because this login has no $name saved." + if (name == "code") " Ask the person for the code, or to type it in themselves." else "", failed = true)
            Triple(name, spot, value)
        }
        values.forEach { (_, spot, value) -> browser.fillSecret(spot, value, site) }
        ToolResult("Filled in the ${values.joinToString(" and ") { it.first }} at $site.")
    }
}

private val FIELDS = listOf("username", "password", "code")

/** An id that's short enough for a model to copy, and the same every time. */
internal fun shortId(long: String) = MessageDigest.getInstance("SHA-256").digest(long.encodeToByteArray()).joinToString("") { "%02x".format(it) }.take(10)

private fun String.toUrl(): HttpUrl? = trim().let { if ("://" in it) it else "https://$it" }.toHttpUrlOrNull()

/** Whether a login saved for [sites] may be filled in at [page]. Goes by the page's own address, so a page that only looks the part gets nothing. */
internal fun fits(sites: List<String>, page: HttpUrl): Boolean = sites.any { text ->
    val saved = text.toUrl() ?: return@any false
    val domain = page.topPrivateDomain()
    when {
        // Without encryption only at home, and only what was saved that way.
        !page.isHttps -> !saved.isHttps && "http://" in text && isLocalHost(page.host) && page.host == saved.host && page.port == saved.port
        page.host == saved.host -> page.port == saved.port || (domain != null && page.port == 443)
        // Like accounts.example.com for example.com.
        else -> domain != null && domain == saved.topPrivateDomain() && page.port == 443
    }
}

/** What a command gets from the password manager: the name of a variable, and which field of which item goes in it. */
internal class Wanted(val name: String, val item: String, val field: String) {
    suspend fun words(vault: Vault) = "${visible(field)} of \"${visible(vault.item(item).title).take(100)}\" (as $name)"
}

/** Reads lines like `GITHUB_TOKEN=3f2a91c0de/password`. Null if one doesn't make sense. */
internal fun wanted(text: String): List<Wanted>? = text.split('\n', ',').map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
    val (name, item, field) = WANTED.matchEntire(line)?.destructured ?: return null
    Wanted(name, item, field)
}.takeIf { all -> all.size <= 20 && all.distinctBy { it.name.uppercase() }.size == all.size }

/** What [args] ask for, opened. */
internal suspend fun secretsIn(args: JsonObject, vault: Vault?): Map<String, String> {
    val asked = args.text("secrets")?.takeIf { it.isNotBlank() } ?: return emptyMap()
    val all = vault?.let { wanted(asked) } ?: throw ChatException(Vault.ODD)
    return all.associate { it.name to vault.field(vault.item(it.item), it.field, "give a command ${it.name}") }
}

/** What to ask about a command that's handed secrets, or null if it isn't. */
internal suspend fun Vault.doubt(args: JsonObject): Doubt? = args.text("secrets")?.takeIf { it.isNotBlank() }?.let { secrets ->
    Doubt("This command is handed ${wanted(secrets)?.map { it.words(this) }?.joinToString() ?: "secrets"} from $name. A command can send what it's given anywhere, so only allow one you understand.", always = "Always allow this exact command with these secrets in this chat")
}

internal fun Vault.parameter() = Triple("secrets?", "string", "Secrets from $name that the command needs, as environment variables. One to a line, each a name of your choice, the id from ${Vault.FIND} and a field: GITHUB_TOKEN=3f2a91c0de/password. Use them by that name in the command. You won't see them, and the person is always asked.")

internal fun JsonObject.without(name: String) = JsonObject(this - name)

/** This schema with one more argument, which isn't required. */
internal fun JsonObject.with(field: Triple<String, String, String>): JsonObject = JsonObject(this + ("properties" to JsonObject((this["properties"] as? JsonObject).orEmpty() + schema(field).getValue("properties") as JsonObject)))

/** The password manager on the server that does the work, for an app to show. */
@kotlinx.serialization.Serializable
data class HomeVault(val name: String, val count: Int? = null, val busy: Boolean = false, val note: String? = null)

private val WANTED = Regex("([A-Za-z_][A-Za-z0-9_]{0,99})\\s*=\\s*([0-9a-f]{10})/([^/,\\n]{1,100})")

internal fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.contentOrNull?.ifBlank { null }
