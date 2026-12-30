package app.swarm.core

enum class ArtifactKind(val label: String) { PAGE("Web page"), DRAWING("Drawing"), DOCUMENT("Document"), CODE("Code") }

/** One time the model wrote it out. */
data class ArtifactVersion(val messageId: String, val code: String, val finished: Boolean)

/** Something made in a chat that's worth opening on its own, with every version of it, oldest first. */
data class Artifact(val key: String, val name: String, val kind: ArtifactKind, val language: String, val versions: List<ArtifactVersion>)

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

/** Everything made in this version of a chat. The same name again is a new version of the same thing. */
fun artifacts(path: List<Message>): List<Artifact> {
    val found = LinkedHashMap<String, Artifact>()
    path.filter { it.role == Role.ASSISTANT }.forEach { message ->
        var count = 0
        (message.steps.map { it.text } + message.text).filter { "```" in it || "~~~" in it }.flatMap { parseMarkdown(it) }.filterIsInstance<Block.Code>().forEach { block ->
            val kind = block.artifactKind() ?: return@forEach
            val key = (block.name ?: block.ownTitle())?.lowercase() ?: "${message.id}/${count++}"
            val version = ArtifactVersion(message.id, block.code, block.closed || message.state != MessageState.STREAMING)
            found[key] = Artifact(key, block.artifactName(), kind, block.language, found[key]?.versions.orEmpty() + version)
        }
    }
    return found.values.toList()
}

/** A name to save it under. */
fun Artifact.fileName(): String {
    val clean = name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[^\\p{L}\\p{N} ._()-]"), "").trim(' ', '.').take(80).ifEmpty { "swarm" }
    if (Regex("\\.[A-Za-z0-9]{1,8}$").containsMatchIn(clean)) return clean
    return clean + when (kind) {
        ArtifactKind.PAGE -> ".html"
        ArtifactKind.DRAWING -> ".svg"
        ArtifactKind.DOCUMENT -> ".md"
        ArtifactKind.CODE -> EXTENSIONS[language.lowercase()] ?: ".txt"
    }
}

private val EXTENSIONS = mapOf(
    "python" to ".py", "py" to ".py", "javascript" to ".js", "js" to ".js", "typescript" to ".ts", "ts" to ".ts", "tsx" to ".tsx", "jsx" to ".jsx",
    "kotlin" to ".kt", "java" to ".java", "csharp" to ".cs", "cs" to ".cs", "cpp" to ".cpp", "c" to ".c", "go" to ".go", "rust" to ".rs", "ruby" to ".rb", "php" to ".php",
    "bash" to ".sh", "sh" to ".sh", "shell" to ".sh", "powershell" to ".ps1", "css" to ".css", "json" to ".json", "yaml" to ".yaml", "yml" to ".yaml", "sql" to ".sql", "csv" to ".csv", "xml" to ".xml", "toml" to ".toml",
)

/**
 * A page around something a model wrote, so it can run without being trusted.
 * It's boxed in: it can't reach the internet, except for libraries from cdnjs,
 * or see anything of Swarm's or the browser's.
 */
fun boxedPage(code: String): String {
    val inside = code.replace("&", "&amp;").replace("\"", "&quot;")
    return """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline' 'unsafe-eval' https://cdnjs.cloudflare.com; style-src 'unsafe-inline' https://cdnjs.cloudflare.com; font-src data: https://cdnjs.cloudflare.com; img-src data: blob:; media-src data: blob:">
<title>Swarm</title><style>html,body,iframe{margin:0;border:0;width:100%;height:100%;background:#fff}iframe{position:fixed;inset:0}</style></head>
<body><iframe sandbox="allow-scripts allow-forms allow-modals" srcdoc="$inside"></iframe></body></html>"""
}

/** Tells models how to make something that can be opened on its own. */
internal const val ARTIFACT_HINT = "When you write a page, document or program that the person will want to keep, put all of it in one code block with a file name, like ```html name=budget.html. " +
    "To change it later, write it out in full again under the same name. A page has to be a single file, and can only load libraries from cdnjs.cloudflare.com. Put a document that has code blocks in it between lines of four backticks."
