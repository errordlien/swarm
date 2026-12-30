package app.swarm.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle

enum class Ink { WORD, TEXT, NUMBER, NOTE, NAME }

/** Part of some code to colour, from [start] up to [end]. */
data class Inked(val start: Int, val end: Int, val ink: Ink)

private val Words = (
    "abstract as async await break case catch class const continue data def default defer del do elif else enum except export extends false final finally fn for from fun func function " +
        "global go if impl implements import in interface internal is lambda let match module mut namespace new nil none not null object of open or and override package pass private protected pub " +
        "public raise return select self static struct super suspend switch this throw trait true try type typeof union unless until use using val var void when where while with yield " +
        "echo then fi done esac local begin end insert into update set delete create table join left right inner on group order by limit values param foreach process function"
    ).split(' ').toSet()

private val HashNotes = setOf("python", "py", "sh", "bash", "shell", "zsh", "powershell", "ps1", "yaml", "yml", "toml", "ruby", "rb", "r", "dockerfile", "makefile", "perl", "hcl", "terraform", "tf", "conf", "nginx", "graphql")
private val DashNotes = setOf("sql", "lua", "haskell", "hs")
private val Markup = setOf("html", "xml", "svg", "vue", "xhtml")
/** Nothing to colour, or something these rules would colour wrongly. */
private val Plain = setOf("", "text", "txt", "plain", "plaintext", "markdown", "md", "csv", "log", "console", "output")

/** Longer than this and colouring it again for every new word of a reply would be felt. */
private const val MOST = 40_000

/** What to colour in some code. It goes by looks, not by each language's grammar, so it's right often enough to help reading and no more. */
fun inks(code: String, language: String): List<Inked> {
    val lang = language.trim().lowercase()
    if (lang in Plain || code.length > MOST) return emptyList()
    val found = mutableListOf<Inked>()
    var at = 0
    fun upTo(mark: String, from: Int) = code.indexOf(mark, from).let { if (it < 0) code.length else it }
    while (at < code.length) {
        val c = code[at]
        val start = at
        fun next(text: String) = code.startsWith(text, start)
        when {
            lang in Markup && next("<!--") -> { at = minOf(code.length, upTo("-->", at) + 3); found += Inked(start, at, Ink.NOTE) }
            lang in Markup && c == '<' && code.getOrNull(at + 1)?.let { it.isLetter() || it == '/' } == true -> {
                at += if (code[at + 1] == '/') 2 else 1
                val name = at
                while (at < code.length && (code[at].isLetterOrDigit() || code[at] in "-:")) at++
                found += Inked(name, at, Ink.WORD)
            }
            // In a page's text an apostrophe is only an apostrophe.
            lang in Markup && c == '\'' -> at++
            // Only after a space, or it's part of a word like $# or a web address.
            c == '#' && lang in HashNotes && (at == 0 || code[at - 1].isWhitespace()) -> { at = upTo("\n", at); found += Inked(start, at, Ink.NOTE) }
            next("--") && lang in DashNotes -> { at = upTo("\n", at); found += Inked(start, at, Ink.NOTE) }
            next("//") && lang !in HashNotes && lang !in DashNotes && lang !in Markup && code.getOrNull(at - 1) != ':' -> { at = upTo("\n", at); found += Inked(start, at, Ink.NOTE) }
            next("/*") && lang !in HashNotes && lang !in Markup -> { at = minOf(code.length, upTo("*/", at + 2) + 2); found += Inked(start, at, Ink.NOTE) }
            next("\"\"\"") || (next("'''") && lang in HashNotes) -> { at = minOf(code.length, upTo(code.substring(at, at + 3), at + 3) + 3); found += Inked(start, at, Ink.TEXT) }
            // Rust's lifetimes start with one of these and never end.
            c == '"' || c == '`' || (c == '\'' && lang !in setOf("rust", "rs")) -> {
                at++
                while (at < code.length && code[at] != c && (code[at] != '\n' || c == '`')) at += if (code[at] == '\\') 2 else 1
                at = minOf(code.length, at + 1)
                // One that isn't closed on its line isn't a string after all.
                if (code[at - 1] == '\n') at-- else found += Inked(start, at, Ink.TEXT)
            }
            c.isDigit() -> {
                while (at < code.length && (code[at].isLetterOrDigit() || code[at] == '_' || (code[at] == '.' && code.getOrNull(at + 1)?.isDigit() == true))) at++
                found += Inked(start, at, Ink.NUMBER)
            }
            c.isLetter() || c == '_' -> {
                while (at < code.length && (code[at].isLetterOrDigit() || code[at] == '_')) at++
                val word = code.substring(start, at)
                if ((word in Words || (lang == "sql" && word.lowercase() in Words)) && lang !in Markup && code.getOrNull(start - 1) != '.') found += Inked(start, at, Ink.WORD)
                else if (code.getOrNull(at) == '(') found += Inked(start, at, Ink.NAME)
            }
            else -> at++
        }
    }
    return found
}

@Composable
fun coloured(code: String, language: String): AnnotatedString {
    val dark = Look.dark
    return remember(code, language, dark) {
        AnnotatedString(code, inks(code, language).map { AnnotatedString.Range(SpanStyle(color = colourOf(it.ink, dark)), it.start, it.end) })
    }
}

private fun colourOf(ink: Ink, dark: Boolean) = when (ink) {
    Ink.WORD -> if (dark) Color(0xFFFFB454) else Color(0xFF9A4B00)
    Ink.TEXT -> if (dark) Color(0xFFA5D68A) else Color(0xFF2F6B1B)
    Ink.NUMBER -> if (dark) Color(0xFFF79AC0) else Color(0xFFA0286A)
    Ink.NOTE -> if (dark) Color(0xFF8C839C) else Color(0xFF756C84)
    Ink.NAME -> if (dark) Color(0xFF9CC4FF) else Color(0xFF1F5FA8)
}
