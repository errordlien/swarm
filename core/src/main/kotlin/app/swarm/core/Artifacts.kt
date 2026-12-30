package app.swarm.core

enum class ArtifactKind(val label: String) { PAGE("Web page"), DRAWING("Drawing"), DOCUMENT("Document"), CODE("Code") }

/** One time the model wrote it out. [spot] says where, and stays the same while it's being written. */
data class ArtifactVersion(val spot: String, val code: String, val finished: Boolean)

/** Something made in a chat that's worth opening on its own, with every version of it, oldest first. It's [named] if the model gave a file name. */
data class Artifact(val name: String, val named: Boolean, val kind: ArtifactKind, val language: String, val versions: List<ArtifactVersion>)

private const val LONG_CODE = 20
private val TITLE = Regex("<title[^>]*>([^<]{1,80})</title>", RegexOption.IGNORE_CASE)

/** What a code block is, if it's more than a snippet: a page, a drawing, anything named, or long code. */
fun Block.Code.artifactKind(): ArtifactKind? {
    val type = language.lowercase().ifEmpty { name?.substringAfterLast('.', "")?.lowercase().orEmpty() }
    val start = code.trimStart().take(200).lowercase()
    return when {
        type in setOf("html", "htm") && (name != null || start.startsWith("<!doctype") || "<html" in start) -> ArtifactKind.PAGE
        type == "svg" || (type in setOf("xml", "html") && start.startsWith("<svg")) -> ArtifactKind.DRAWING
        type in setOf("markdown", "md") -> ArtifactKind.DOCUMENT
        name != null || code.count { it == '\n' } >= LONG_CODE -> ArtifactKind.CODE
        else -> null
    }
}

/** What to call it, going by its own title if the model didn't name it. */
fun Block.Code.artifactName(): String = name ?: ownTitle() ?: when (artifactKind()) {
    ArtifactKind.CODE, null -> language.ifEmpty { "Code" }
    else -> artifactKind()!!.label
}

private fun Block.Code.ownTitle(): String? = when (artifactKind()) {
    ArtifactKind.PAGE -> TITLE.find(code)?.groupValues?.get(1)?.trim()?.ifEmpty { null }
    ArtifactKind.DOCUMENT -> code.trimStart().lineSequence().first().takeIf { it.startsWith("# ") }?.drop(2)?.trim()?.take(80)?.ifEmpty { null }
    else -> null
}

/** Where the [block]th code block is, in a reply's step or, with [part] after the last of those, its text. */
fun spot(messageId: String, part: Int, block: Int) = "$messageId/$part/$block"

/** Everything made in this version of a chat. The same name again is a new version of the same thing. */
fun artifacts(path: List<Message>): List<Artifact> {
    val found = LinkedHashMap<String, Artifact>()
    path.filter { it.role == Role.ASSISTANT }.forEach { message ->
        val titles = HashSet<String>()
        (message.steps.map { it.text } + message.text).forEachIndexed { part, text ->
            if ("```" !in text && "~~~" !in text) return@forEachIndexed
            parseMarkdown(text).filterIsInstance<Block.Code>().forEachIndexed { at, block ->
                val kind = block.artifactKind() ?: return@forEachIndexed
                val spot = spot(message.id, part, at)
                // Going by a title is a guess, so not for ones many pages have, or for two in one reply.
                val title = block.ownTitle()?.lowercase()?.takeIf { block.name == null && it !in STOCK_TITLES && titles.add("$kind $it") }
                val key = block.name?.let { "$kind ${it.lowercase()}" } ?: title?.let { "$kind title $it" } ?: spot
                val version = ArtifactVersion(spot, block.code, block.closed || message.state != MessageState.STREAMING)
                found[key] = Artifact(block.artifactName(), block.name != null, kind, block.language, found[key]?.versions.orEmpty() + version)
            }
        }
    }
    return found.values.toList()
}

private val STOCK_TITLES = setOf("document", "untitled", "untitled document", "title", "page", "page title", "web page", "website")

/** A name to save it under. */
fun Artifact.fileName(): String {
    val clean = name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[^\\p{L}\\p{N} ._()-]"), "").trim().trimEnd('.', ' ').take(80).ifEmpty { "swarm" }
    val known = when (kind) {
        ArtifactKind.PAGE -> listOf(".html", ".htm")
        ArtifactKind.DRAWING -> listOf(".svg")
        ArtifactKind.DOCUMENT -> listOf(".md", ".markdown", ".mdx", ".txt")
        // Dockerfile and .gitignore are whole names.
        ArtifactKind.CODE -> if (named && (' ' !in clean || '.' in clean)) return clean else listOf(EXTENSIONS[language.lowercase()] ?: ".txt")
    }
    return if (known.any { clean.endsWith(it, ignoreCase = true) }) clean else clean + known.first()
}

private val EXTENSIONS = mapOf(
    "python" to ".py", "py" to ".py", "javascript" to ".js", "js" to ".js", "typescript" to ".ts", "ts" to ".ts", "tsx" to ".tsx", "jsx" to ".jsx",
    "kotlin" to ".kt", "java" to ".java", "csharp" to ".cs", "cs" to ".cs", "cpp" to ".cpp", "c" to ".c", "go" to ".go", "rust" to ".rs", "ruby" to ".rb", "php" to ".php",
    "bash" to ".sh", "sh" to ".sh", "shell" to ".sh", "powershell" to ".ps1", "css" to ".css", "json" to ".json", "yaml" to ".yaml", "yml" to ".yaml", "sql" to ".sql", "csv" to ".csv", "xml" to ".xml", "toml" to ".toml",
)

private val DOCTYPE = Regex("^\\s*(?:<!--.*?-->\\s*)*<!doctype[^>]*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

/**
 * Goes ahead of a page's own code. WebRTC isn't covered by any content policy,
 * so it's taken away, along with frames that would bring it back. Boxed in
 * pages have no storage, and many fall over without it, so they get a stand-in
 * that lasts as long as the page is open.
 */
private const val PAGE_START = """<script>(()=>{
for(const n of ['RTCPeerConnection','webkitRTCPeerConnection','RTCDataChannel','RTCIceGatherer'])try{delete window[n]}catch(e){}
new MutationObserver(l=>{for(const m of l)for(const n of m.addedNodes)if(n.nodeType===1)for(const f of [n,...n.querySelectorAll('iframe,frame')])if(/^i?frame$/i.test(f.localName))f.remove()}).observe(document,{childList:true,subtree:true});
const store=()=>{const m=new Map(),a={getItem:k=>m.has(String(k))?m.get(String(k)):null,setItem:(k,v)=>{m.set(String(k),String(v))},removeItem:k=>{m.delete(String(k))},clear:()=>m.clear(),key:i=>[...m.keys()][i]??null};
return new Proxy({},{get:(_,k)=>k==='length'?m.size:Object.hasOwn(a,k)?a[k]:m.get(k),set:(_,k,v)=>{m.set(String(k),String(v));return true},has:(_,k)=>m.has(k),deleteProperty:(_,k)=>{m.delete(k);return true},ownKeys:()=>[...m.keys()],getOwnPropertyDescriptor:(_,k)=>m.has(k)?{value:m.get(k),enumerable:true,configurable:true,writable:true}:undefined})};
for(const n of ['localStorage','sessionStorage'])Object.defineProperty(window,n,{value:store(),configurable:true});
})()</script>"""

/**
 * A page around something a model wrote, so it can run without being trusted.
 * It can't see anything of Swarm's or the browser's, and is kept from loading
 * or sending anything online, except libraries from cdnjs. Browsers have no
 * airtight way to do that last part, so don't rely on it for secrets.
 */
fun boxedPage(code: String): String {
    val start = DOCTYPE.find(code)?.value
    val inside = ((start ?: "<!doctype html>") + PAGE_START + code.drop(start?.length ?: 0)).replace("&", "&amp;").replace("\"", "&quot;")
    return """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="x-dns-prefetch-control" content="off">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline' 'unsafe-eval' https://cdnjs.cloudflare.com; style-src 'unsafe-inline' https://cdnjs.cloudflare.com; font-src data: https://cdnjs.cloudflare.com; img-src data: blob:; media-src data: blob:; form-action 'none'; base-uri 'none'">
<title>Swarm</title><style>html,body,iframe{margin:0;border:0;width:100%;height:100%;background:#fff}iframe{position:fixed;inset:0}</style></head>
<body><iframe sandbox="allow-scripts allow-forms allow-modals" srcdoc="$inside"></iframe></body></html>"""
}

/** Tells models how to make something that can be opened on its own. */
internal const val ARTIFACT_HINT = "When you write a page, document or program that the person will want to keep, put all of it in one code block with a file name, like ```html name=budget.html. " +
    "To change it later, write it out in full again under the same name. A page has to be a single file, and can only load libraries from cdnjs.cloudflare.com. It can't go online otherwise, use frames, or keep anything once it's closed. Put a document that has code blocks in it between lines of four backticks."
