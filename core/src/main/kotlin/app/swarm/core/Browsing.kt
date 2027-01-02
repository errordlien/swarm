package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ConcurrentHashMap

/** Somewhere a browser can run for this device. */
data class BrowserPlace(
    /** [HERE], [HONEYCOMB], or a linked device's id. */
    val id: String,
    /** In the middle of a sentence, like "this PC". */
    val name: String,
) {
    companion object {
        const val HONEYCOMB = "honeycomb"
        /** What the setting says when no browser may be used. */
        const val OFF = "off"
    }
}

/** The ways to reach browsers, which [SwarmController] has. */
internal interface BrowserPlaces {
    /** Where the next browser is opened, or null for nowhere. */
    suspend fun chosen(): BrowserPlace?
    fun name(place: String): String
    suspend fun line(place: String): BrowserLine
    /** Whether a site is on the network at home, seen from there. Null where that's out of reach by itself. */
    fun atHome(place: String): (suspend (String) -> Boolean)?
}

/** The browsers that chats here use. Each chat has a tab of its own. */
internal class Browsing(private val scope: CoroutineScope, private val places: BrowserPlaces) {
    private class Live(val cdp: Cdp) {
        @Volatile var used = System.nanoTime()
        @Volatile var users = 0
        /** The tab that was last brought to the front. */
        @Volatile var front: String? = null
    }
    /** A chat's tabs. Going back from one that a page opened leads to the one before. */
    private class Mine(val place: String) { val tabs = ArrayDeque<BrowserTab>(); val turn = Mutex() }

    private val turn = Mutex()
    private val live = ConcurrentHashMap<String, Live>()
    private val chats = ConcurrentHashMap<String, Mine>()
    /** Chats whose browser the person is using themselves, so the AI waits. */
    private val held = MutableStateFlow(emptySet<String>())

    fun hold(chat: String, on: Boolean) {
        if (on) chats[chat]?.tabs?.lastOrNull()?.touched = true
        held.update { if (on) it + chat else it - chat }
    }

    /** One line to a browser, shared by everyone here who uses it. */
    suspend fun connect(place: String): Cdp = turn.withLock {
        live[place]?.takeIf { it.cdp.open }?.let { it.used = System.nanoTime(); return@withLock it.cdp }
        val cdp = Cdp(scope, places.line(place))
        try { cdp.call("Target.setDiscoverTargets", "discover" to true, ms = 90_000) } catch (e: Exception) { cdp.close(); throw e }
        val now = Live(cdp).also { live[place] = it }
        scope.launch {
            // A line that nobody uses would keep a browser on the server running.
            while (cdp.open) { delay(30_000); if (now.users == 0 && System.nanoTime() - now.used > IDLE_NANOS) cdp.close() }
        }
        cdp
    }

    /** Keeps the line open meanwhile, for someone who's watching. */
    suspend fun <T> using(place: String, work: suspend (Cdp) -> T): T {
        val cdp = connect(place)
        val now = live[place]
        now?.let { synchronized(it) { it.users++ } }
        try { return work(cdp) } finally { now?.let { synchronized(it) { it.users--; it.used = System.nanoTime() } } }
    }

    /** The tab a chat has now, by the browser's name for it. */
    fun target(chat: String): String? = chats[chat]?.tabs?.lastOrNull()?.target

    fun place(chat: String): String? = chats[chat]?.place

    /** What the chat last saw, without asking the browser. */
    fun glance(chat: String): BrowserTab? = chats[chat]?.tabs?.lastOrNull()

    /** An empty tab that no other chat has, like the one a browser starts with. */
    private suspend fun empty(cdp: Cdp): String? = cdp.call("Target.getTargets").list("targetInfos").filterIsInstance<JsonObject>().firstOrNull { it.text("type") == "page" && it.text("url") == "about:blank" && it.text("openerId") == null && claimed.add(it.text("targetId").orEmpty()) }?.text("targetId")
    private val claimed = ConcurrentHashMap.newKeySet<String>()

    private suspend fun attach(place: String, cdp: Cdp, target: String) = BrowserTab(cdp, scope, target, places.name(place), places.atHome(place), keepsFiles = place != BrowserPlace.HONEYCOMB && place != EMPTY.id && !isPreview(place)).attach()

    /** Has the chat's tab do something, once the person has let go of it. */
    private suspend fun with(chat: String, mine: Mine, work: suspend (BrowserTab) -> String): String = mine.turn.withLock {
        held.first { chat !in it }
        using(mine.place) { cdp ->
            var tab = mine.tabs.lastOrNull() ?: throw ChatException(NO_PAGE)
            if (!tab.open) {
                // The line may have been closed while nobody used it. The tab can still be there.
                val before = tab
                tab = try { attach(mine.place, cdp, before.target) } catch (_: CdpException) { mine.tabs.clear(); throw ChatException(NO_PAGE) }
                tab.allowed += before.allowed
                mine.tabs.clear()
                mine.tabs += tab
            }
            // In a window, a tab behind another one isn't drawn, and clicks on it can wait for good.
            val now = live[mine.place]
            if (now != null && now.front != tab.target) { now.front = tab.target; runCatching { cdp.call("Target.activateTarget", "targetId" to tab.target) } }
            // If it went wrong, the person may have put another one in front.
            val said = try { work(tab) } catch (e: ChatException) { now?.front = null; throw e }
            val next = tab.followed() ?: return@using said
            val new = attach(mine.place, cdp, next).also { it.allowed += tab.allowed }
            mine.tabs += new
            "That opened a new tab, which you're in now.\n" + new.arrive()
        }
    }

    suspend fun on(chat: String, work: suspend (BrowserTab) -> String): String = with(chat, chats[chat] ?: throw ChatException(NO_PAGE), work)

    /** [at] is for one other than the person's choice. */
    suspend fun open(chat: String, url: HttpUrl, home: Boolean, at: String? = null): String {
        val place = at?.let { BrowserPlace(it, places.name(it)) } ?: places.chosen() ?: throw ChatException("There's no browser to use now. The person can choose one in Settings, under Tools.")
        // The one it was in stays as it is, if the person has since chosen another.
        val mine = chats.compute(chat) { _, now -> now?.takeIf { it.place == place.id } ?: Mine(place.id) }!!
        mine.turn.withLock {
            held.first { chat !in it }
            val last = mine.tabs.lastOrNull()
            if (last == null || !last.open) using(mine.place) { cdp ->
                val again = last?.let { runCatching { attach(mine.place, cdp, it.target) }.getOrNull() }
                val tab = again ?: attach(mine.place, cdp, empty(cdp) ?: cdp.call("Target.createTarget", "url" to "about:blank").text("targetId") ?: throw BrowserGoneException())
                last?.let { tab.allowed += it.allowed }
                mine.tabs.clear()
                mine.tabs += tab
            }
        }
        return with(chat, mine) { tab -> if (home) tab.allowed += url.host; tab.go(url) }
    }

    suspend fun back(chat: String): String {
        val mine = chats[chat] ?: throw ChatException(NO_PAGE)
        return with(chat, mine) { tab ->
            try { tab.back() } catch (e: ChatException) {
                if (mine.tabs.size < 2 || e is BrowserGoneException) throw e
                mine.tabs.removeLast()
                tab.detach()
                mine.tabs.last().read(1)
            }
        }
    }

    /** Lets go of a browser, as it's about to be closed or emptied. */
    fun drop(place: String) { live.remove(place)?.cdp?.close(); chats.values.removeAll { it.place == place } }

    fun forget(chat: String) {
        val mine = chats.remove(chat) ?: return
        held.update { it - chat }
        val cdp = live[mine.place]?.cdp?.takeIf { it.open } ?: return
        scope.launch { mine.tabs.forEach { runCatching { cdp.call("Target.closeTarget", "targetId" to it.target) } } }
    }

    fun close() = live.keys.toList().forEach(::drop)

    companion object {
        private const val IDLE_NANOS = 10 * 60 * 1_000_000_000L
        const val NO_PAGE = "No page is open. Use browser_open first."
    }
}

/** What models can do with a browser. [pages] are addresses the chat was given, and [sees] says whether the model takes pictures. */
internal fun browserTools(browsing: Browsing, chat: String, /** Null if there's only the [preview]. */ place: BrowserPlace?, pages: FoundPages, sees: Boolean, /** With nobody watching: the only sites it may be on. */ sites: List<String>? = null, /** Where the chat's own app is shown, if it can run one. */ preview: String? = null, /** Whether the person named this site themselves. */ named: (String) -> Boolean = { true }): List<Tool> {
    val asked = ConcurrentHashMap.newKeySet<HttpUrl>()
    fun address(args: JsonObject) = args.text("url")?.trim()?.let { if ("://" in it || it.isEmpty()) it else "https://$it" }?.toHttpUrlOrNull()
    fun isBack(args: JsonObject) = args.text("url")?.trim()?.lowercase() == "back"
    fun tab() = browsing.glance(chat)
    fun site() = tab()?.view?.url?.toHttpUrlOrNull()?.host ?: "this site"
    fun spot(args: JsonObject): Pair<BrowserTab, PageSpot>? = tab()?.let { tab -> try { tab to tab.spot(args.text("ref").orEmpty()) } catch (_: ChatException) { null } }
    fun isApp(url: HttpUrl?) = preview != null && url?.host in setOf("localhost", "127.0.0.1")
    /** In there nothing is signed in, and it's the chat's own work, so trying it out needs no asking. */
    fun inApp() = preview != null && browsing.place(chat) == preview
    fun barred(host: String) = sites != null && !(inApp() && host in setOf("localhost", "127.0.0.1")) && !WatchExtra.covers(sites, host)
    fun off(host: String) = "${visible(host)} isn't one of the sites the person lets you use by yourself: ${sites.orEmpty().joinToString()}. Don't look for a way around it. If you need it, say so in your answer."
    /** What's on the open page is only for it to see on those sites, wherever a link or the site itself went. */
    suspend fun kept(leaving: Boolean = false, run: suspend () -> ToolResult): ToolResult {
        if (!leaving) tab()?.view?.url?.toHttpUrlOrNull()?.host?.takeIf(::barred)?.let { return ToolResult("The open page is on another site. ${off(it)} Open one of those.", failed = true) }
        val result = run()
        return tab()?.view?.url?.toHttpUrlOrNull()?.host?.takeIf(::barred)?.let { ToolResult("That led to another site. ${off(it)}", failed = true) } ?: result
    }
    fun tool(name: String, title: String, description: String, schema: JsonObject, asks: Boolean, doubt: (suspend (JsonObject, Boolean) -> Doubt?)? = null, about: (JsonObject) -> String? = { null }, covers: (JsonObject) -> String = { site() }, run: suspend (JsonObject) -> ToolResult) = Tool(
        name, title, description, schema, asks = asks, extra = true, known = { args -> if (name == OPEN) isApp(address(args)) else inApp() }, doubt = doubt, about = about, run = { args -> if (sites == null || name == OPEN) run(args) else kept { run(args) } }, covers = covers, shares = "browser", looks = sites != null,
        browser = { browsing.place(chat) ?: place?.id ?: preview },
    )
    /** Yes to this covers clicking and typing on the same site. */
    fun onSite(why: String? = null) = Doubt(why, covers = listOf(site()), always = "Allow on ${visible(site())} in this chat")
    suspend fun told(work: suspend () -> String): ToolResult = ToolResult(work()).also { tab()?.links()?.forEach(pages::add) }

    return listOfNotNull(
        tool(
            OPEN, "Open in the browser",
            (if (preview == null) "" else "Shows an app you started in the workspace at http://localhost:PORT, where you can try it out freely. ") + if (place == null) "Nothing else can be opened." else "Opens a page in a real browser on ${place.name}, which the person can watch and take over. Use it when a site has to be used: clicking, filling in forms, or pages that need a sign-in. To look something up or read public pages, use $ASK_WEB instead: this browser may be signed in to sites. Returns the page as text, where things you can use have a number, like [3] button \"Save\".",
            schema(Triple("url", "string", "Full address, or \"back\" for the page before")), asks = true,
            doubt = { args, outside -> if (isBack(args)) null else address(args)?.let { url -> if (barred(url.host)) Doubt(instead = off(url.host)) else Pages.doubt(url, pages, outside).also { if (it != null) asked += url } ?: if (outside && !named(url.host)) Doubt("You didn't name this site, and the browser may be signed in there.", covers = listOf(url.host), always = "Allow on ${visible(url.host)} in this chat") else null } },
            // Where it goes, and not the page it's on, or a yes to clicking there would do for any address.
            covers = { args -> "open ${address(args)?.host ?: "nothing"}" },
        ) { args ->
            if (isBack(args)) return@tool kept(leaving = true) { told { browsing.back(chat) } }
            val url = address(args)?.takeIf { it.username.isEmpty() && it.password.isEmpty() } ?: return@tool ToolResult("That isn't a full web address.", failed = true)
            if (place == null && !isApp(url)) return@tool ToolResult("Only an app that runs in the workspace can be opened, at http://localhost and its port. To read the web, use $ASK_WEB.", failed = true)
            val opened = told { browsing.open(chat, url, url in asked || isApp(url), preview.takeIf { isApp(url) }) }
            tab()?.view?.url?.toHttpUrlOrNull()?.host?.takeIf(::barred)?.let { ToolResult("That led to another site. ${off(it)}", failed = true) } ?: opened
        },
        tool(
            CLICK, "Click", "Clicks something on the open page and returns what changed.",
            schema(Triple("ref", "string", "The number in [ ] in front of it, or for something without one, its exact words")), asks = true,
            doubt = { args, _ -> spot(args)?.let { (tab, spot) -> Clicks.doubt(spot, tab.isSubmit(spot), ::onSite) } },
            about = { args -> spot(args)?.let { (_, spot) -> "\"${visible(spot.name.ifEmpty { "Something without a name" }).take(200)}\" on ${visible(site())}" } },
        ) { args -> told { browsing.on(chat) { tab -> tab.click(tab.spot(args.text("ref").orEmpty())) } } },
        tool(
            TYPE, "Type", "Fills in a field on the open page, replacing what's there, and returns what changed. For a dropdown, give one of its choices. For a date, write 2027-01-31. Passwords, codes and card details are for the person: use browser_hand_over.",
            schema(Triple("ref", "string", "The number in [ ] in front of the field"), Triple("text", "string", "What to put in"), Triple("enter?", "boolean", "Press Enter afterwards, as for a search")), asks = true,
            doubt = { args, outside -> spot(args)?.let { (tab, spot) -> if (tab.isSecret(spot)) null else Clicks.typing(spot, args.text("text").orEmpty(), args.text("enter") == "true", ::onSite) ?: if (outside && !named(site())) onSite("You didn't name this site, and what's typed there goes to whoever runs it.") else null } },
            about = { args -> spot(args)?.let { (_, spot) -> "Into \"${visible(spot.name.ifEmpty { "a field without a name" }).take(200)}\" on ${visible(site())}" } },
        ) { args -> told { browsing.on(chat) { tab -> tab.type(tab.spot(args.text("ref").orEmpty()), args.text("text").orEmpty(), args.text("enter") == "true") } } },
        tool(
            READ, "Read the open page", "Returns the open page again, for when it's long or may have changed by itself.",
            schema(Triple("part?", "integer", "Which part of a long page"), Triple("find?", "string", "Only show lines around these words"), Triple("more?", "boolean", "Go to the end of the page first, so that it loads more")), asks = false,
        ) { args -> told { browsing.on(chat) { tab ->
            val words = args.text("find")?.trim().orEmpty()
            if (args.text("more") == "true") tab.further() else if (words.isNotEmpty()) tab.find(words) else tab.read(args.text("part")?.toDoubleOrNull()?.toInt() ?: 1)
        } } },
        if (!sees) null else tool(
            LOOK, "Look at the open page", "Shows you a picture of what's in view on the open page. Only for what the text doesn't tell you, like a chart or a layout.", schema(), asks = false,
        ) { _ ->
            var look: Look? = null
            browsing.on(chat) { tab -> look = tab.look(); "" }
            ToolResult("The picture follows.", looks = listOfNotNull(look))
        },
        tool(
            HAND_OVER, "Over to you in the browser", "Asks the person to do something in the browser themselves, and waits until they're done. For signing in, passwords, codes, payments, captchas and picking files, which you can't do.",
            schema(Triple("reason", "string", "What they should do, in one short sentence")), asks = true,
            doubt = { args, _ ->
                if (tab() != null) runCatching { browsing.on(chat) { it.show(); "" } }
                Doubt(visible(args.text("reason").orEmpty()).take(300), once = true)
            },
        ) { _ -> told { "The person says it's done.\n" + browsing.on(chat) { it.read(1) } } },
    )
}

internal const val OPEN = "browser_open"
internal const val CLICK = "browser_click"
internal const val TYPE = "browser_type"
internal const val READ = "browser_read"
internal const val LOOK = "browser_look"
/** The person does this one, so its question has buttons of its own. */
const val HAND_OVER = "browser_hand_over"

/**
 * What a click or typing may do, going by what the page calls things. Looking
 * around is free. Anything that changes something asks once for each site, and
 * what's hard to take back asks every time.
 */
internal object Clicks {
    private val FREE = Regex(
        """^(search|find|go|next|previous|prev|back|close|dismiss|menu|main menu|open menu|navigation|more|see more|see all|view all|view|show|show more|show less|show all|read more|load more|less|expand|collapse|filters?|sort|sort by.*|order by.*|details|options|play|pause|mute|help|home|top|back to top|refresh|reload|zoom in|zoom out|got it|ok|no thanks|not now|skip|maybe later|print|copy|copy link|""" +
            """(accept|reject|allow|decline|deny|agree to)?( all| only| the)?( necessary| essential| optional)?( only)? ?cookies?.*|(accept|reject|decline) all|manage cookies.*|search .*|show .*|view .*|open .*menu.*|toggle .*|close .*|next .*|previous .*|page \d+|\d+)$""",
    )
    private val COOKIES = Regex("(accept|reject|allow|decline|deny|agree to)?( all| only| the)?( necessary| essential| optional)?( only)? ?cookies?|(accept|reject|decline) all")
    private val GRAVE = Regex(
        """\b(buy|pay|payment|purchase|(place|complete|submit|confirm|send)( \w+)? order|order now|check ?out|subscribe|unsubscribe|donate|bid|book|reserve|confirm|send|post|publish|submit|reply|comment|tweet|delete|remove|erase|discard|destroy|deactivate|""" +
            """close( \w+)? account|cancel \w+.*|transfer|withdraw|deposit|approve|accept|agree|sign here|authori[sz]e|allow|grant|install|merge|deploy|reset|revoke|invite|apply|vote|enrol?l|register|create account|sign up|lodge|terminate|refund|finish|log ?out|sign ?out|empty|restore|overwrite)\b""",
    )
    private val GRAVE_LINK = Regex("""\b(buy now|pay now|delete|remove|unsubscribe|deactivate|close account|cancel (subscription|order|booking|membership|plan).*|confirm|approve|authori[sz]e|revoke|log ?out|sign ?out)\b""")
    private val LOOKS = setOf("tab", "treeitem", "DisclosureTriangle", "listbox", "combobox", "textbox", "searchbox", "spinbutton", "slider", "Date", "DateTime", "InputTime")

    fun doubt(spot: PageSpot, submits: Boolean, onSite: (String?) -> Doubt): Doubt? {
        val name = spot.name.lowercase().replace(Regex("[^\\p{L}\\p{N} ]+"), " ").replace(Regex("\\s+"), " ").trim()
        if (spot.role == "link") return if (name.length < 60 && GRAVE_LINK.containsMatchIn(name)) Doubt(HARD, once = true) else null
        if (spot.role in LOOKS || spot.role == "StaticText" && !GRAVE.containsMatchIn(name)) return null
        val grave = GRAVE.containsMatchIn(name)
        if (FREE.matches(name) && (!grave || COOKIES.matches(name))) return null
        // A menu only opens. What's in it is asked about by itself.
        if (spot.folds && !submits) return null
        if (grave) return Doubt(HARD, once = true)
        return onSite(if (name.isEmpty()) "The page doesn't say what this does." else null)
    }

    fun typing(spot: PageSpot, text: String, enter: Boolean, onSite: (String?) -> Doubt): Doubt? {
        val searches = spot.role == "searchbox" || Regex("""\b(search|find|filter|look up)\b""").containsMatchIn(spot.name.lowercase())
        if (searches) return if (text.length <= 100 && '\n' !in text) null else onSite(null)
        return if (enter) Doubt("Pressing Enter here may send it.", once = true) else onSite(null)
    }

    private const val HARD = "This may be hard to take back, so Swarm always asks."
}
