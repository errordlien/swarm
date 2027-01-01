package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What goes with a request for a picture. */
class Picture(val name: String, val mime: String, val bytes: ByteArray)

/** The shape of a picture, as the two kinds of image API put it. */
enum class Shape(val size: String, val ratio: String) { SQUARE("1024x1024", "1:1"), LANDSCAPE("1536x1024", "3:2"), PORTRAIT("1024x1536", "2:3") }

private val IMAGE_MODEL = Regex("image|dall-e|flux|stable-?diffusion|sdxl|\\bsd-?[x\\d]|imagen|seedream|recraft|ideogram|hidream|kolors|playground-v", RegexOption.IGNORE_CASE)

/** Whether a model makes pictures, going by its name. */
fun makesPictures(model: String): Boolean = IMAGE_MODEL.containsMatchIn(model)

/** The same, going by what a provider's list says [about] it. Most say nothing. */
internal fun makesPictures(model: String, about: JsonObject): Boolean {
    val makes = ((about["architecture"] as? JsonObject) ?: about)["output_modalities"] as? JsonArray
    if (makes != null) return makes.any { (it as? JsonPrimitive)?.content == "image" }
    return about.text("type") == "image" || makesPictures(model)
}

/** Models at a provider: the ones that make pictures, and those Swarm can't tell about. [problem] is why there may be more. */
class PictureModels(val known: List<String>, val others: List<String> = emptyList(), val problem: String? = null)

/** The model that makes pictures: the one the person picked, or the only one there is, unless they turned it off. */
fun Settings.pictureModel(): ModelRef? = imageModel?.let { ref -> provider(ref.providerId)?.let { ref.copy(providerId = it.id) } }
    ?: if (noImages) null else near.flatMap { p -> models[p.id].orEmpty().filter { makesPictures(it) && !hides(p.id, it) }.map { ModelRef(p.id, it) } }.singleOrNull()

/** Each one costs money or minutes, and a model can get carried away. */
private const val MOST = 10

/** Makes and changes pictures with the model the person picked for that. */
internal fun imageTool(client: ChatClient, provider: Provider, key: String?, model: String, files: ChatFiles): Tool {
    var made = 0
    return Tool(
        "make_image", "Make a picture",
        "Makes a picture from a description, or changes pictures that are already in this chat. Use it for photos, art, logos and illustrations. For charts and diagrams, use code or SVG instead, which gets the words and numbers right. " +
            "The person sees the picture straight away, but you don't, so don't describe details as if you had seen them.",
        parse(SCHEMA) as JsonObject, asks = false, extra = true,
    ) { args ->
        val prompt = args.text("prompt")?.trim()?.takeIf { it.isNotEmpty() } ?: return@Tool ToolResult("There was no description of the picture.", failed = true)
        if (made >= MOST) return@Tool ToolResult("That's $MOST pictures in one reply already. Ask the person before making more.", failed = true)
        val from = args.list("images").mapNotNull { (it as? JsonPrimitive)?.content }.map { name ->
            val file = files.find(name)?.takeIf { it.kind == AttachmentKind.IMAGE }
                ?: return@Tool ToolResult("There's no picture called \"$name\" in this chat. It has: ${files.list().filter { it.kind == AttachmentKind.IMAGE }.joinToString { it.name }.ifEmpty { "none" }}.", failed = true)
            Picture(file.name, file.mime, files.bytes(file.name) ?: return@Tool ToolResult("\"$name\" isn't on this device.", failed = true))
        }
        val shape = Shape.entries.firstOrNull { it.name.equals(args.text("shape"), ignoreCase = true) }
        made++
        val bytes = client.picture(provider, key, model, prompt, shape, from)
        val mime = SwarmController.imageType(bytes) ?: return@Tool ToolResult("The provider sent something that isn't a picture Swarm can show.", failed = true)
        val base = args.text("file_name").orEmpty().ifBlank { prompt.replace('/', ' ').take(40) }.replace(Regex("\\.(png|jpe?g|webp|gif)$", RegexOption.IGNORE_CASE), "")
        val name = madeName(base, mime.substringAfter('/').replace("jpeg", "jpg"))
        ToolResult("Made \"$name\". The person can see it. To change it, name it in images.", files = listOf(MadeFile(name, mime, bytes)))
    }
}

private const val SCHEMA = """{"type":"object","properties":{
"prompt":{"type":"string","description":"What to show: subject, setting, style, light and any words in it. When changing a picture, say what to change and what to keep."},
"images":{"type":"array","items":{"type":"string"},"description":"Names of pictures in this chat to change or draw on. Leave out to start from nothing."},
"shape":{"type":"string","enum":["square","landscape","portrait"],"description":"Optional."},
"file_name":{"type":"string","description":"A short name for the file. Optional."}},"required":["prompt"]}"""
