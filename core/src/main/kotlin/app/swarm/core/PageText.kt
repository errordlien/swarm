package app.swarm.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Something on a page that can be used, which the model calls by [ref]. */
internal class PageSpot(
    val ref: Int,
    /** The browser's own number for it, which lasts as long as the page does. */
    val node: Int,
    val frame: String,
    val role: String,
    val name: String,
    /** It opens or closes something, like a menu. */
    val folds: Boolean,
)

/** A field as the page wrote it, which says more than how it looks. */
internal class FieldFacts(val tag: String, val attributes: Map<String, String>) {
    private fun of(name: String) = attributes[name]?.trim()?.lowercase().orEmpty()
    val type: String get() = of("type")

    /**
     * Whether what goes in here is nobody's business but the person's: passwords,
     * codes and cards. They fill those in themselves, and models never see them.
     */
    fun secret(label: String): Boolean {
        if (tag !in setOf("input", "textarea", "select") || type in BUTTONS) return false
        if (type == "password") return true
        if (of("autocomplete").split(' ').any { it.startsWith("cc-") || it == "one-time-code" || it.endsWith("-password") }) return true
        return sequenceOf(of("name"), of("id"), of("placeholder"), of("aria-label"), of("data-testid"), label.lowercase()).any { SECRET.containsMatchIn(it.replace(CAMEL, "$1 $2").replace('_', ' ').replace('-', ' ')) }
    }

    private companion object {
        val BUTTONS = setOf("checkbox", "radio", "button", "submit", "reset", "image", "file", "range", "color", "hidden")
        val CAMEL = Regex("([a-z])([A-Z])")
        val SECRET = Regex(
            """\b(passwords?|passwd|pwd|passcodes?|passphrase|pass phrase|pin|pin code|pin number|otp|totp|mfa|2fa|tfa|cvv2?|cvc2?|csc|cvn|security code|verification code|one time (code|password)|auth(entication)? code|login code|sign in code|sms code|""" +
                """card ?(number|no|num)|cc ?(number|num|no|csc|exp)|credit ?card|debit ?card|account ?(number|no)|bsb|iban|(secret|private|api|recovery|backup) ?(key|code|phrase|token)|seed phrase|tfn|tax file number|medicare (number|no))\b""",
        )
    }
}

/**
 * A page in words, from what the browser tells screen readers. That says what
 * things are and leaves out what nobody sees, so it's short enough for small
 * models. What can be used has a number in front.
 */
internal class PageText(
    private val number: (node: Int) -> Int,
    private val field: (node: Int) -> FieldFacts?,
    /** Said of a field at any time since the page opened. */
    private val secret: (node: Int) -> Boolean,
    /** The tree inside a frame on the page, by the node that holds it, or null if it's another site's. */
    private val inside: (node: Int) -> Pair<String, List<JsonObject>>?,
) {
    val lines = mutableListOf<String>()
    val links = mutableListOf<String>()
    val spots = mutableListOf<PageSpot>()
    /** Words that aren't part of anything with a number, for pages that don't say what can be clicked. */
    val words = mutableListOf<PageSpot>()
    /** Hosts of frames that weren't read. */
    var closed = 0
        private set
    private val line = StringBuilder()
    private var start = ""
    private var labelled: String? = null

    private fun flush() {
        val text = line.toString().replace(Regex("\\s+"), " ").trim()
        line.clear()
        // A label right after what it's for says nothing new.
        if (text.isNotEmpty() && text != "|" && text != labelled) lines += start + text
        labelled = null
        start = ""
    }

    private fun add(text: String) { if (line.isNotEmpty()) line.append(' '); line.append(text) }

    fun read(frame: String, nodes: List<JsonObject>) {
        val byId = nodes.associateBy { it.text("nodeId") }
        nodes.firstOrNull()?.let { walk(it, byId, frame, 0) }
        flush()
    }

    private fun children(node: JsonObject, all: Map<String?, JsonObject>) = node.list("childIds").mapNotNull { all[(it as? JsonPrimitive)?.content] }

    private fun walk(node: JsonObject, all: Map<String?, JsonObject>, frame: String, depth: Int) {
        if (depth > MAX_DEPTH) return
        fun deeper() = children(node, all).forEach { walk(it, all, frame, depth + 1) }
        if (node.text("ignored") == "true") return deeper()
        val role = node.inner("role").text("value").orEmpty()
        val name = clean(node.inner("name").text("value").orEmpty())
        val dom = node.text("backendDOMNodeId")?.toIntOrNull()
        val facts = node.list("properties").filterIsInstance<JsonObject>().associate { it.text("name").orEmpty() to it.inner("value").text("value") }
        when {
            role == "StaticText" -> if (name.isNotEmpty()) { add(name); if (dom != null) words += PageSpot(0, dom, frame, role, name, false); if (line.length > LONG_LINE) flush() }
            role == "InlineTextBox" || role == "ListMarker" -> Unit
            role == "LineBreak" -> flush()
            role == "Iframe" || role == "IframePresentational" -> {
                flush()
                val other = dom?.let(inside)
                if (other != null) read(other.first, other.second)
                else if (facts["hidden"] != "true" && name.isNotEmpty()) { closed++; lines += "(Part of the page from another site, \"${name.take(80)}\", isn't shown here.)" } else closed++
            }
            dom != null && (role in USED || (facts["focusable"] == "true" && role in MAYBE && name.isNotEmpty())) -> {
                val spot = PageSpot(number(dom), dom, frame, role, name, facts["expanded"] != null || facts["hasPopup"].let { it != null && it != "false" })
                spots += spot
                facts["url"]?.let(links::add)
                // A link in the middle of a sentence stays there.
                val inline = role == "link" && line.isNotEmpty()
                if (!inline) flush()
                val named = role in VALUED || role in TICKED
                // Nor does one right before it.
                if (named && lines.lastOrNull().let { it != null && it.trimEnd(':', '*', ' ') == name.trimEnd(':', '*', ' ') }) lines.removeLast()
                add(describe(spot, node, facts, dom))
                if (role !in INLINE || line.length > LONG_LINE) flush()
                if (named) labelled = name
                if (role in HOLDS) deeper()
            }
            role == "heading" -> { flush(); start = "#".repeat(facts["level"]?.toIntOrNull()?.coerceIn(1, 6) ?: 2) + " "; deeper(); flush() }
            role == "image" || role == "img" -> if (name.isNotEmpty()) add("(picture: ${name.take(120)})")
            role == "listitem" -> { flush(); start = "- "; deeper(); flush() }
            role == "row" || role == "LayoutTableRow" -> { flush(); children(node, all).forEach { cell -> walk(cell, all, frame, depth + 1); if (line.isNotEmpty()) line.append(" |") }; if (line.endsWith(" |")) line.setLength(line.length - 2); flush() }
            role in CELLS -> deeper()
            role == "dialog" || role == "alertdialog" || role == "alert" -> { flush(); lines += "(${if (role == "alert") "Notice" else "Box in front of the page"}${if (name.isEmpty()) "" else ": ${name.take(120)}"})"; deeper(); flush() }
            role in BLOCKS -> { flush(); deeper(); flush() }
            else -> deeper()
        }
    }

    private fun describe(spot: PageSpot, node: JsonObject, facts: Map<String, String?>, dom: Int): String {
        val value = clean(node.inner("value").text("value").orEmpty())
        val hides = secret(dom) || field(dom)?.secret(spot.name) == true
        val what = when {
            hides -> "private field"
            spot.role == "combobox" && field(dom)?.tag == "select" -> "dropdown"
            else -> SPOKEN[spot.role] ?: spot.role.lowercase()
        }
        val kind = field(dom)?.type?.takeIf { it in setOf("date", "time", "datetime-local", "month", "week", "email", "tel", "number", "url", "file") }
        return buildString {
            append("[${spot.ref}] ").append(if (kind != null && !hides) "$kind field" else what)
            if (spot.name.isNotEmpty()) append(" \"${spot.name.take(200)}\"")
            if (hides) append(" (for the person to fill in)")
            // With more fields than were looked at, what the rest are isn't known.
            else if (field(dom) != null && spot.role in VALUED && value.isNotEmpty() && value != spot.name) append(" = \"${value.take(300)}\"")
            val states = listOfNotNull(
                when (facts["checked"] ?: facts["pressed"]) { "true" -> "on"; "mixed" -> "partly on"; "false" -> "off".takeIf { spot.role in TICKED }; else -> null },
                "selected".takeIf { facts["selected"] == "true" }, when (facts["expanded"]) { "true" -> "open"; "false" -> "closed"; else -> null },
                "disabled".takeIf { facts["disabled"] == "true" }, "required".takeIf { facts["required"] == "true" }, "not valid".takeIf { facts["invalid"].let { it != null && it != "false" } },
            )
            if (states.isNotEmpty()) append(" (${states.joinToString()})")
        }
    }

    companion object {
        private const val MAX_DEPTH = 400
        private const val LONG_LINE = 300
        /** Brackets and quotes stay, as the model sees them for what they are, but nothing hidden, and no line of its own. */
        fun clean(text: String) = visible(text).replace(Regex("\\s+"), " ").trim()

        private val INLINE = setOf("link")
        private val TICKED = setOf("checkbox", "radio", "switch", "menuitemcheckbox", "menuitemradio")
        private val VALUED = setOf("textbox", "searchbox", "combobox", "spinbutton", "slider", "Date", "DateTime", "InputTime", "ColorWell")
        private val USED = TICKED + VALUED + setOf("button", "link", "tab", "menuitem", "option", "treeitem", "listbox", "DisclosureTriangle", "PopUpButton")
        /** Used only if they can have the focus, as pages do with things they made into buttons. */
        private val MAYBE = setOf("generic", "image", "img", "gridcell", "row", "listitem", "LabelText", "group")
        /** What's in these is worth showing too. */
        private val HOLDS = setOf("listbox", "treeitem")
        private val CELLS = setOf("cell", "gridcell", "columnheader", "rowheader", "LayoutTableCell")
        private val BLOCKS = setOf(
            "paragraph", "article", "banner", "blockquote", "complementary", "contentinfo", "form", "generic", "group", "list", "main", "navigation", "region", "search", "section", "table", "grid", "rowgroup",
            "DescriptionList", "DescriptionListTerm", "DescriptionListDetail", "term", "definition", "figure", "Pre", "menu", "menubar", "toolbar", "tablist", "tabpanel", "status", "log", "LabelText", "Legend", "RootWebArea", "Details", "feed", "tree",
        )
        private val SPOKEN = mapOf("textbox" to "text field", "searchbox" to "search field", "combobox" to "text field with choices", "spinbutton" to "number field", "DisclosureTriangle" to "button", "PopUpButton" to "dropdown", "menuitemcheckbox" to "menu item", "menuitemradio" to "menu item", "menuitem" to "menu item", "generic" to "button", "image" to "button", "img" to "button", "gridcell" to "cell", "ColorWell" to "colour field")
    }
}
