package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** What a page said the last time it was read. */
internal class PageView(val title: String, val url: String, val lines: List<String>, val spots: List<PageSpot>, val words: List<PageSpot>, /** Which page this was. Another one, or the same one loaded again, has another. */ val load: String)

/**
 * One tab, as the AI uses it: reads the page as text, clicks and types. It
 * never runs scripts a model wrote, and never reads or fills in what
 * [FieldFacts.secret] names.
 */
internal class BrowserTab(
    private val cdp: Cdp,
    private val scope: CoroutineScope,
    val target: String,
    /** Where the browser is, in words, like "this PC". */
    val place: String,
    /** Whether a site's name leads to the network at home, as seen from where the browser is. Null where the browser can't get there anyway. */
    private val atHome: (suspend (String) -> Boolean)?,
    /** Whether files can be saved where the browser is, when the person uses it. */
    private val keepsFiles: Boolean,
) {
    private lateinit var session: String
    private lateinit var forget: () -> Unit
    private var mainFrame = target
    private val loading = MutableStateFlow(false)
    @Volatile private var load = ""
    @Volatile private var moves = 0
    /** What happened by itself while the AI did something, to tell it. */
    private val asides = java.util.concurrent.ConcurrentLinkedQueue<String>()
    /** Whether the AI is doing something this moment. Otherwise the tab is the person's. */
    @Volatile private var acting = false
    /** A question is in front of the page that came up while the tab was the person's. Nothing else works until it's gone. */
    @Volatile private var waits = false
    /** Tabs the page opened. */
    private val opened = ConcurrentHashMap.newKeySet<String>()
    /** Places at home the person said yes to. */
    val allowed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** The person used this page by hand, so there may be things on it that only they should see. */
    @Volatile var touched = false

    private val numbers = HashMap<Int, Int>()
    private var next = 1
    /** Fields that ever held something private, even if the page now shows it as plain text. */
    private val secrets: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    private var facts = mapOf<Int, FieldFacts>()
    var view: PageView? = null
        private set

    private suspend fun call(method: String, vararg params: Pair<String, Any?>, ms: Long = 30_000) = cdp.call(method, *params, session = session, ms = ms)

    suspend fun attach(): BrowserTab {
        session = cdp.call("Target.attachToTarget", "targetId" to target, "flatten" to true).text("sessionId") ?: throw BrowserGoneException()
        forget = cdp.onEvent(::hear)
        call("Page.enable")
        val tree = call("Page.getFrameTree").inner("frameTree").inner("frame")
        mainFrame = tree.text("id") ?: target
        load = tree.text("loaderId").orEmpty()
        call("DOM.enable")
        call("Accessibility.enable")
        // Or pages take it that nobody's looking, and wait.
        runCatching { call("Emulation.setFocusEmulationEnabled", "enabled" to true) }
        if (atHome != null) call("Fetch.enable", "patterns" to listOf(mapOf("urlPattern" to "*", "resourceType" to "Document", "requestStage" to "Request")))
        return this
    }

    val open: Boolean get() = cdp.open && !gone
    @Volatile private var gone = false

    /** Lets go of it. The tab itself stays. */
    fun detach() {
        gone = true
        forget()
        scope.launch { runCatching { cdp.call("Target.detachFromTarget", "sessionId" to session) } }
    }

    private fun hear(event: Cdp.Event) {
        if (event.session == null) {
            val info = event.params.inner("targetInfo")
            if (event.method == "Target.targetCreated" && info.text("type") == "page" && info.text("openerId") == target) opened += info.text("targetId") ?: return
            if (event.method == "Target.targetDestroyed" && event.params.text("targetId") == target) gone = true
            return
        }
        if (event.session != session) return
        val of = event.params.text("frameId")
        when (event.method) {
            "Page.frameStartedNavigating", "Page.frameStartedLoading" -> if (of == mainFrame) loading.value = true
            "Page.frameStoppedLoading", "Page.loadEventFired" -> if (of == null || of == mainFrame) loading.value = false
            "Page.frameNavigated" -> event.params.inner("frame").let { frame ->
                if (frame["parentId"] == null) { mainFrame = frame.text("id") ?: mainFrame; load = frame.text("loaderId").orEmpty(); moves++; touched = false }
            }
            "Page.navigatedWithinDocument" -> if (of == mainFrame) moves++
            "Page.javascriptDialogClosed" -> waits = false
            "Page.javascriptDialogOpening" -> if (!acting) waits = true else {
                val type = event.params.text("type")
                val said = PageText.clean(event.params.text("message").orEmpty()).take(500)
                // A yes to a question is the person's to give.
                val yes = type == "alert" || type == "beforeunload"
                if (type != "beforeunload") asides += if (type == "alert") "The page showed a message: \"$said\"" else "The page asked \"$said\" and Swarm said no for now. If the person wants a yes, use browser_hand_over so they can answer it themselves."
                scope.launch { runCatching { call("Page.handleJavaScriptDialog", "accept" to yes) } }
            }
            "Page.fileChooserOpened" -> asides += "The page wants a file from the person's computer. Only the person can pick one: use browser_hand_over."
            "Page.downloadWillBegin" -> if (acting) asides += "The page wanted to save a file, \"${PageText.clean(event.params.text("suggestedFilename").orEmpty()).take(100)}\". Only the person can do that: use browser_hand_over."
            "Fetch.requestPaused" -> scope.launch { runCatching { gate(event.params) } }
            "Inspector.targetCrashed" -> asides += "The page crashed. Open it again."
            "Inspector.detached" -> gone = true
        }
    }

    /** Keeps the AI off the network at home, wherever a page sends it. */
    private suspend fun gate(request: JsonObject) {
        val id = request.text("requestId") ?: return
        val url = request.inner("request").text("url")?.toHttpUrlOrNull()
        val stop = acting && url != null && url.host !in allowed && (!FoundPages.isPublic(url) || atHome!!(url.host))
        if (!stop) { call("Fetch.continueRequest", "requestId" to id); return }
        asides += "The page tried to go to ${url!!.host}, which is on the person's own network, so Swarm stopped it."
        call("Fetch.failRequest", "requestId" to id, "errorReason" to "BlockedByClient")
    }

    /**
     * Does one thing for the AI, then waits for the page to settle. Anything a
     * page starts by itself in that time is the AI's doing too.
     */
    private suspend fun <T> act(action: suspend () -> T): T {
        asides.clear()
        opened.clear()
        acting = true
        try {
            if (waits) { waits = false; runCatching { call("Page.handleJavaScriptDialog", "accept" to false) } }
            hands(off = true)
            return action()
        } finally {
            acting = false
            if (cdp.open) scope.launch { if (!acting) runCatching { hands(off = false) } }
        }
    }

    private suspend fun hands(off: Boolean) {
        runCatching { call("Page.setInterceptFileChooserDialog", "enabled" to off) }
        if (keepsFiles) runCatching { call("Page.setDownloadBehavior", "behavior" to if (off) "deny" else "default") }
    }

    /** Waits until the page has loaded, or stopped changing for a moment. */
    private suspend fun settle(before: Int) {
        // Long enough for a click to have started something.
        withTimeoutOrNull(300) { while (!loading.value && moves == before) delay(25) }
        withTimeoutOrNull(LOAD_MS) { loading.first { !it } }
        withTimeoutOrNull(4_000) { quiet() }
        withTimeoutOrNull(LOAD_MS) { loading.first { !it } }
    }

    private suspend fun quiet() {
        try {
            inPage(mainFrame, QUIET, wait = true)
        } catch (_: CdpException) {
            // It went to another page meanwhile.
            delay(300)
        }
    }

    /** Runs one of Swarm's own scripts beside the page's, where the page can't see or change it. */
    private suspend fun inPage(frame: String, script: String, node: Int? = null, vararg args: Any?, wait: Boolean = false): String? {
        val world = call("Page.createIsolatedWorld", "frameId" to frame, "worldName" to "swarm").text("executionContextId")!!.toInt()
        val on = node?.let { call("DOM.resolveNode", "backendNodeId" to it, "executionContextId" to world).inner("object").text("objectId") }
        val answer = call(
            "Runtime.callFunctionOn", "functionDeclaration" to script, "objectId" to on, "executionContextId" to world.takeIf { on == null }, "arguments" to args.map { mapOf("value" to it) },
            "returnByValue" to true, "awaitPromise" to wait, "userGesture" to true, "silent" to true,
        )
        if (on != null) scope.launch { runCatching { call("Runtime.releaseObject", "objectId" to on) } }
        if (answer["exceptionDetails"] != null) throw CdpException("script")
        return answer.inner("result").text("value")
    }

    suspend fun address(): String = call("Page.getFrameTree").inner("frameTree").inner("frame").let { it.text("url").orEmpty() + it.text("urlFragment").orEmpty() }
    suspend fun host(): String = address().toHttpUrlOrNull()?.host.orEmpty()

    // What the AI does

    suspend fun go(url: HttpUrl): String = act {
        val before = moves
        loading.value = true
        val answer = call("Page.navigate", "url" to url.toString(), ms = 60_000)
        val problem = answer.text("errorText")
        // The page stays as it was for a download, or an answer with nothing in it.
        if (problem != null) { loading.value = false; if (asides.isEmpty()) asides += "The page couldn't be opened: ${problem.removePrefix("net::").replace('_', ' ').lowercase()}." }
        settle(before)
        told(null)
    }

    /** Reads a page that opened by itself. */
    suspend fun arrive(): String = act {
        withTimeoutOrNull(LOAD_MS) {
            while (true) {
                val ready = try { inPage(mainFrame, "function() { return document.location.protocol.startsWith('http') ? document.readyState : '' }") } catch (_: CdpException) { null }
                if (ready == "complete") break
                delay(100)
            }
        }
        settle(moves)
        told(null)
    }

    suspend fun back(): String = act {
        val history = call("Page.getNavigationHistory")
        val at = history.text("currentIndex")?.toIntOrNull() ?: 0
        val entry = (history.list("entries").getOrNull(at - 1) as? JsonObject)?.takeIf { it.text("url").orEmpty().startsWith("http") } ?: throw ChatException("There's no page to go back to.")
        val before = moves
        call("Page.navigateToHistoryEntry", "entryId" to entry.text("id")!!.toInt())
        settle(before)
        told(null)
    }

    /** Finds what the model means: a number, or for something without one, its words. */
    fun spot(ref: String): PageSpot {
        val page = view ?: throw ChatException("Read the page first with browser_read.")
        val typed = ref.trim().removePrefix("[").removeSuffix("]").trim()
        typed.toDoubleOrNull()?.toInt()?.let { n -> return page.spots.firstOrNull { it.ref == n } ?: throw ChatException("There's no [$n] on the page now. Numbers change when the page does. Use browser_read to see what's there.") }
        val words = typed.trim('"').lowercase()
        if (words.isEmpty()) throw ChatException("Say what to click: its number from the page.")
        return (page.spots + page.words).let { all -> all.firstOrNull { it.name.lowercase() == words } ?: all.filter { words in it.name.lowercase() }.distinctBy { it.node }.singleOrNull() }
            ?: throw ChatException("There's nothing on the page that says just \"${visible(typed).take(100)}\". Use the number in front of what you mean.")
    }

    suspend fun click(spot: PageSpot): String {
        val old = view
        return act {
            same()
            val before = moves
            val (x, y) = reach(spot)
            if (x != null && y != null) mouse(x, y) else inPage(spot.frame, "function() { this.click() }", spot.node)
            settle(before)
            told(old)
        }
    }

    /** The person, and the questions they were asked, went by the page as it was read. */
    private fun same() { if (view?.load != load) throw ChatException("The page has changed since you read it. Use browser_read to see what's there now.") }

    /** Where to click it, after bringing it into view. Null if it takes up no room, as with boxes that pages draw themselves. */
    private suspend fun reach(spot: PageSpot): Pair<Double?, Double?> {
        try {
            call("DOM.scrollIntoViewIfNeeded", "backendNodeId" to spot.node)
        } catch (e: CdpException) {
            if ("layout" in e.said || "visible" in e.said) return null to null
            throw ChatException("That isn't on the page any more. Use browser_read to see what's there.", e)
        }
        val quad = try { call("DOM.getContentQuads", "backendNodeId" to spot.node).list("quads") } catch (_: CdpException) { emptyList() }
            .mapNotNull { q -> (q as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.toDoubleOrNull() }?.takeIf { it.size == 8 } }
            .firstOrNull { q -> val w = q.filterIndexed { i, _ -> i % 2 == 0 }; val h = q.filterIndexed { i, _ -> i % 2 == 1 }; w.max() - w.min() > 1 && h.max() - h.min() > 1 } ?: return null to null
        val x = quad.filterIndexed { i, _ -> i % 2 == 0 }.average()
        val y = quad.filterIndexed { i, _ -> i % 2 == 1 }.average()
        // A click would go to whatever is in front.
        val front = try { inPage(spot.frame, IN_FRONT, spot.node) } catch (_: CdpException) { null }
        if (front != null && front != "ok") throw ChatException("Something is in front of it${if (front.isBlank()) "" else ", which says \"${PageText.clean(front).take(150)}\""}. Deal with that first, like closing a box or a cookie notice.")
        return x to y
    }

    private suspend fun mouse(x: Double, y: Double) {
        call("Input.dispatchMouseEvent", "type" to "mouseMoved", "x" to x, "y" to y)
        call("Input.dispatchMouseEvent", "type" to "mousePressed", "x" to x, "y" to y, "button" to "left", "buttons" to 1, "clickCount" to 1)
        // A box that the click opened keeps this waiting until it's answered.
        call("Input.dispatchMouseEvent", "type" to "mouseReleased", "x" to x, "y" to y, "button" to "left", "clickCount" to 1)
    }

    /** What the person fills in themselves. */
    fun isSecret(spot: PageSpot): Boolean = spot.node in secrets || facts[spot.node]?.secret(spot.name) == true

    fun isSubmit(spot: PageSpot): Boolean = facts[spot.node]?.let { it.type == "submit" || it.type == "image" } == true

    suspend fun type(spot: PageSpot, text: String, enter: Boolean): String {
        if (isSecret(spot)) throw ChatException("That's for a password, a code or card details, which only the person fills in. Use browser_hand_over and ask them to.")
        val old = view
        return act {
            same()
            val before = moves
            look(spot)
            if (isSecret(spot)) throw ChatException("That's for a password, a code or card details, which only the person fills in. Use browser_hand_over and ask them to.")
            when (val how = inPage(spot.frame, FILL, spot.node, text)) {
                "type" -> {
                    reach(spot)
                    call("DOM.focus", "backendNodeId" to spot.node)
                    inPage(spot.frame, SELECT, spot.node)
                    if (text.isEmpty()) key("Backspace", 8) else call("Input.insertText", "text" to text)
                }
                "done" -> Unit
                "readonly" -> throw ChatException("That field can't be changed.")
                else -> throw ChatException(if (how?.startsWith("choices") == true) "That isn't one of the choices. They are: ${PageText.clean(how.removePrefix("choices")).take(1_500)}" else "That isn't something to type in. Use browser_click for it.")
            }
            if (enter) key("Enter", 13, "\r")
            settle(before)
            told(old)
        }
    }

    private suspend fun key(name: String, code: Int, text: String? = null) {
        call("Input.dispatchKeyEvent", "type" to if (text == null) "rawKeyDown" else "keyDown", "key" to name, "code" to name, "windowsVirtualKeyCode" to code, "text" to text)
        call("Input.dispatchKeyEvent", "type" to "keyUp", "key" to name, "code" to name, "windowsVirtualKeyCode" to code)
    }

    /** Goes to the end of the page, where many load more. */
    suspend fun further(): String {
        val old = view
        return act {
            inPage(mainFrame, "function() { window.scrollBy(0, 1e6); for (const e of document.querySelectorAll('main, [role=main], [role=feed]')) e.scrollTop = 1e9 }")
            delay(700)
            settle(moves)
            told(old)
        }
    }

    suspend fun read(part: Int): String = act { refresh(); told(null, part, fresh = true) }

    suspend fun find(words: String): String = act {
        val page = refresh()
        val hits = page.lines.indices.filter { words.lowercase() in page.lines[it].lowercase() }
        if (hits.isEmpty()) return@act head(page) + "\"${visible(words)}\" isn't on the page."
        val shown = hits.take(30).flatMap { (it - 2)..(it + 2) }.filter { it in page.lines.indices }.distinct().sorted()
        head(page) + shown.withIndex().joinToString("\n") { (i, at) -> (if (i > 0 && shown[i - 1] != at - 1) "...\n" else "") + page.lines[at] } + if (hits.size > 30) "\n\n(${hits.size - 30} more places.)" else ""
    }

    /** A picture of what's in view. */
    suspend fun look(): Look = act {
        refresh()
        val shown = secrets.toList() + facts.filter { (node, field) -> field.secret(view!!.spots.firstOrNull { it.node == node }?.name.orEmpty()) }.keys
        val plain = shown.distinct().any { node -> try { inPage(view!!.spots.firstOrNull { it.node == node }?.frame ?: mainFrame, "function() { return String(this.type !== 'password' && !!this.value) }", node) == "true" } catch (_: CdpException) { false } }
        if (plain || (touched && foreign > 0)) throw ChatException("There may be private details of the person's in view, so Swarm took no picture. browser_read still works, and leaves those out.")
        val picture = call("Page.captureScreenshot", "format" to "jpeg", "quality" to 70, "optimizeForSpeed" to true).text("data") ?: throw ChatException("The page couldn't be pictured.")
        Look("page.jpg", "image/jpeg", Base64.getDecoder().decode(picture))
    }

    /** Brings the tab to the front, for the person. */
    suspend fun show() { touched = true; call("Page.bringToFront") }

    // For filling in a saved sign-in, without the model

    /** Which site the field is part of, like `https://example.com`. That can be another one than the page's, and the browser says it, not the page. */
    suspend fun originOf(ref: String): String {
        val spot = spot(ref)
        return origins(call("Page.getFrameTree").inner("frameTree"))[spot.frame]?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: throw ChatException("That part of the page isn't from a website.")
    }

    private fun origins(tree: JsonObject): Map<String, String> = mapOf(tree.inner("frame").text("id").orEmpty() to tree.inner("frame").text("securityOrigin").orEmpty()) + tree.list("childFrames").filterIsInstance<JsonObject>().flatMap { origins(it).entries }.associate { it.key to it.value }

    /** Fills in [value] if the field is still part of [origin], checked in the same step. The value isn't kept, and no error has it. */
    suspend fun fillSecret(ref: String, value: String, origin: String) {
        val spot = spot(ref)
        secrets += spot.node
        val answer = try { act { same(); inPage(spot.frame, FILL_SECRET, spot.node, value, origin) } } catch (_: CdpException) { null }
        when (answer) {
            "done" -> Unit
            "moved" -> throw ChatException("The page changed to another site, so nothing was filled in.")
            else -> throw ChatException("That field couldn't be filled in.")
        }
    }

    // Reading

    private var foreign = 0
    private var links = emptyList<HttpUrl>()

    /** Where the page's links lead, which the model may go to without having made them up. */
    fun links(): List<HttpUrl> = links

    private suspend fun look(spot: PageSpot) { facts = facts + (spot.node to describe(spot.node)) }

    private suspend fun describe(node: Int): FieldFacts {
        val dom = call("DOM.describeNode", "backendNodeId" to node).inner("node")
        val parts = dom.list("attributes").map { (it as? JsonPrimitive)?.content.orEmpty() }
        return FieldFacts(dom.text("localName").orEmpty().ifEmpty { dom.text("nodeName").orEmpty().lowercase() }, parts.chunked(2).filter { it.size == 2 }.associate { it[0].lowercase() to it[1] })
    }

    private suspend fun refresh(): PageView {
        for (again in 2 downTo 0) try { return readPage() } catch (e: CdpException) {
            // It was going somewhere else just then.
            if (again == 0) throw ChatException("The page couldn't be read. Try again in a moment.", e)
            delay(500)
            withTimeoutOrNull(LOAD_MS) { loading.first { !it } }
        }
        error("unreachable")
    }

    private suspend fun readPage(): PageView = coroutineScope {
        val tree = call("Page.getFrameTree").inner("frameTree")
        val main = tree.inner("frame")
        val now = main.text("loaderId").orEmpty()
        if (now != load || view?.load != now) { if (view?.load != now) { numbers.clear(); secrets.clear(); facts = emptyMap() }; load = now }
        val home = main.text("url")?.toHttpUrlOrNull()?.host
        fun all(of: JsonObject): List<JsonObject> = of.list("childFrames").filterIsInstance<JsonObject>().flatMap { listOf(it.inner("frame")) + all(it) }
        val frames = all(tree)
        // Blank ones are written by the page itself.
        val near = frames.filter { f -> f.text("url").orEmpty().let { it.startsWith("about:") || it.toHttpUrlOrNull()?.host == home } }.take(MAX_FRAMES)
        foreign = frames.size - near.size
        val nodes = async { nodes(main.text("id")!!) }
        val parts = near.map { f -> async { try { val id = f.text("id")!!; call("DOM.getFrameOwner", "frameId" to id).text("backendNodeId")!!.toInt() to (id to nodes(id)) } catch (_: CdpException) { null } } }.mapNotNull { it.await() }.toMap()
        val whole = nodes.await()
        val few = Semaphore(20)
        facts = (whole + parts.values.flatMap { it.second }).filter { it.inner("role").text("value") in FIELDS && it.text("ignored") != "true" }.mapNotNull { it.text("backendDOMNodeId")?.toIntOrNull() }.distinct().take(MAX_FIELDS)
            .map { node -> async { few.withPermit { try { node to describe(node) } catch (_: CdpException) { null } } } }.mapNotNull { it.await() }.toMap()
        facts.filter { it.value.type == "password" }.keys.forEach(secrets::add)
        val text = PageText({ numbers.getOrPut(it) { next++ } }, facts::get, { node -> node in secrets }, parts::get)
        text.read(main.text("id")!!, whole)
        foreign = maxOf(foreign, text.closed)
        links = text.links.mapNotNull { it.toHttpUrlOrNull() }.distinct().take(1_000)
        PageView(PageText.clean(whole.firstOrNull()?.inner("name")?.text("value").orEmpty()), main.text("url").orEmpty() + main.text("urlFragment").orEmpty(), text.lines, text.spots, text.words, now).also { view = it }
    }

    private suspend fun nodes(frame: String) = call("Accessibility.getFullAXTree", "frameId" to frame).list("nodes").filterIsInstance<JsonObject>()

    /** A tab the page opened in this time, to carry on in. */
    fun followed(): String? = opened.lastOrNull()

    private fun head(page: PageView) = (if (asides.isEmpty()) "" else asides.joinToString("\n", postfix = "\n\n")) + "Page: ${page.title.take(200).ifEmpty { "(no title)" }}\nAddress: ${spoken(page.url)}\n\n"

    /** What the page says now, or if it's still the [old] one, what's different. */
    private suspend fun told(old: PageView?, part: Int = 1, fresh: Boolean = false): String {
        val page = if (fresh) view!! else refresh()
        val host = page.url.toHttpUrlOrNull()
        if (atHome != null && host != null && host.host !in allowed && (!FoundPages.isPublic(host) || atHome.invoke(host.host))) {
            view = null
            throw ChatException("This page is on the person's own network, so Swarm doesn't show it. browser_open asks them about it.")
        }
        if (old != null && old.load == page.load && old.url.substringBefore('#') == page.url.substringBefore('#')) {
            val before = old.lines.groupingBy { it }.eachCount().toMutableMap()
            val new = page.lines.indices.filter { at -> val left = before[page.lines[at]] ?: 0; if (left > 0) before[page.lines[at]] = left - 1; left == 0 }
            val gone = before.values.sum()
            if (new.isEmpty() && gone == 0) return head(page) + "Nothing on the page changed."
            val changed = new.withIndex().joinToString("\n") { (i, at) -> (if (i > 0 && new[i - 1] != at - 1) "...\n" else "") + page.lines[at] }
            if (new.size < page.lines.size * 0.6 && changed.length < PART) return head(page) + "The rest of the page is the same." + (if (new.isEmpty()) "" else " New or changed:\n$changed") + if (gone > 0) "\n\n($gone ${if (gone == 1) "line" else "lines"} went away.)" else ""
        }
        if (page.lines.isEmpty()) return head(page) + "(There are no words on the page.)"
        val parts = parts(page.lines)
        val at = part.coerceIn(1, parts.size)
        return head(page) + parts[at - 1] + if (parts.size > 1) "\n\n(Part $at of ${parts.size}. Use browser_read with part, or with find to look for words.)" else ""
    }

    companion object {
        private const val PART = 10_000
        private const val LOAD_MS = 20_000L
        private const val MAX_FRAMES = 20
        private const val MAX_FIELDS = 400
        private val FIELDS = setOf("textbox", "searchbox", "combobox", "spinbutton", "Date", "DateTime", "InputTime", "button", "slider")

        fun parts(lines: List<String>): List<String> {
            val parts = mutableListOf(StringBuilder())
            for (line in lines.flatMap { it.chunked(PART) }) {
                if (parts.last().isNotEmpty() && parts.last().length + line.length > PART) parts += StringBuilder()
                parts.last().append(line).append('\n')
            }
            return parts.map { it.toString().trimEnd() }
        }

        private val PRIVATE = Regex("code|token|key|secret|session|sid|auth|pass|sig|ticket|assertion|saml|state|nonce|otp", RegexOption.IGNORE_CASE)
        /** An address as models see it, without what would let someone in. */
        fun spoken(url: String): String {
            val parsed = url.toHttpUrlOrNull() ?: return visible(url.substringBefore('#')).take(300)
            return visible(parsed.newBuilder().username("").password("").query(null).fragment(null).apply {
                for (i in 0 until parsed.querySize) addQueryParameter(parsed.queryParameterName(i), if (PRIVATE.containsMatchIn(parsed.queryParameterName(i)) && parsed.queryParameterValue(i) != null) "..." else parsed.queryParameterValue(i))
            }.build().toString()).take(400)
        }

        /** Until nothing has changed for a moment. */
        private const val QUIET = """function() { return new Promise(done => {
            let timer = setTimeout(end, 400); const last = setTimeout(end, 3000);
            const watch = new MutationObserver(() => { clearTimeout(timer); timer = setTimeout(end, 400) });
            function end() { watch.disconnect(); clearTimeout(timer); clearTimeout(last); done('') }
            watch.observe(document, { subtree: true, childList: true, characterData: true, attributes: true, attributeFilter: ['hidden', 'disabled', 'aria-expanded', 'aria-hidden', 'open', 'value'] })
        }) }"""

        /** "ok", or the words of what's in front of this. */
        private const val IN_FRONT = """function() {
            const e = this.nodeType === 1 ? this : this.parentElement; if (!e) return 'ok';
            const box = [...e.getClientRects()].find(r => r.width > 1 && r.height > 1); if (!box) return 'ok';
            let top = document.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2);
            while (top && top.shadowRoot) { const deeper = top.shadowRoot.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2); if (!deeper || deeper === top) break; top = deeper }
            if (!top) return 'ok';
            const up = n => n.parentNode || n.host; for (let n = top; n; n = up(n)) if (n === e) return 'ok'; for (let n = e; n; n = up(n)) if (n === top) return 'ok';
            if ([...(e.labels || [])].some(l => l.contains(top) || top.contains(l))) return 'ok';
            return (top.innerText || top.getAttribute('aria-label') || '').slice(0, 200) }"""

        /** Sets what typing can't, and otherwise says how to go about it. */
        private const val FILL = """function(text) {
            const tag = this.localName, type = (this.type || '').toLowerCase(), view = this.ownerDocument.defaultView;
            if (this.disabled || this.readOnly) return 'readonly';
            const tell = () => { this.dispatchEvent(new view.Event('input', { bubbles: true })); this.dispatchEvent(new view.Event('change', { bubbles: true })) };
            if (tag === 'select') {
                const wanted = text.trim().toLowerCase(), all = [...this.options], of = o => (o.label || o.text).trim().toLowerCase();
                const one = all.find(o => of(o) === wanted) || all.find(o => o.value.toLowerCase() === wanted) || (all.filter(o => of(o).includes(wanted)).length === 1 && wanted && all.find(o => of(o).includes(wanted)));
                if (!one || one.disabled) return 'choices' + all.filter(o => !o.disabled).map(o => (o.label || o.text).trim()).join('; ').slice(0, 1500);
                this.focus(); one.selected = true; tell(); return 'done' }
            if (tag === 'input' && ['date', 'time', 'datetime-local', 'month', 'week', 'color', 'range'].includes(type)) {
                this.focus(); Object.getOwnPropertyDescriptor(view.HTMLInputElement.prototype, 'value').set.call(this, text); tell();
                return this.value || !text ? 'done' : 'choices' + ({ date: 'a date like 2027-01-31', time: 'a time like 14:30', 'datetime-local': '2027-01-31T14:30', month: '2027-01', week: '2027-W05' }[type] || 'another kind of value') }
            if (tag === 'input' && ['checkbox', 'radio', 'button', 'submit', 'reset', 'image', 'file', 'hidden'].includes(type)) return 'no';
            return tag === 'input' || tag === 'textarea' || this.isContentEditable || this.getAttribute('role') ? 'type' : 'no' }"""

        private const val SELECT = """function() { if (this.select) this.select(); else { const s = this.ownerDocument.defaultView.getSelection(); s.selectAllChildren(this) } }"""

        private const val FILL_SECRET = """function(value, origin) {
            const view = this.ownerDocument.defaultView;
            if (view.origin !== origin || view.location.origin !== origin) return 'moved';
            if (this.localName !== 'input' || this.disabled || this.readOnly || !this.isConnected) return 'no';
            this.focus(); Object.getOwnPropertyDescriptor(view.HTMLInputElement.prototype, 'value').set.call(this, value);
            this.dispatchEvent(new view.Event('input', { bubbles: true })); this.dispatchEvent(new view.Event('change', { bubbles: true })); return 'done' }"""
    }
}
