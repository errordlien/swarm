package app.swarm.core

/** A provider's models, each once, however many of the person's devices have them. */
class ModelGroup(
    val name: String,
    /** By device, with null for this one, which comes first. */
    internal val offers: Map<String?, Offer>,
) {
    val models: List<String> = offers.values.flatMap { it.models }.distinct()

    val devices: List<String?> get() = offers.keys.toList()

    /** Where [model] can run. */
    fun places(model: String): List<String?> = offers.filterValues { model in it.models }.keys.toList()

    /** [model] on [device], even if it isn't listed there, or null if that device doesn't have this provider. */
    fun on(device: String?, model: String): ModelRef? = offers[device]?.let { ModelRef(it.providerId, model, device) }

    fun has(ref: ModelRef): Boolean = offers[ref.device]?.providerId == ref.providerId
}

/** Everything there is to pick from. A provider on several devices is one group, by its id if settings were synced, or else its name. */
val SwarmState.modelGroups: List<ModelGroup> get() {
    val all = settings.providers.map { null to Offer(it.id, it.name, settings.models[it.id].orEmpty()) } + settings.devices.flatMap { d -> d.offers.map { d.id to it } }
    val groups = mutableListOf<LinkedHashMap<String?, Offer>>()
    all.forEach { (device, offer) ->
        // Two of the same name on one device are different things.
        val free = groups.filter { device !in it }
        val group = free.firstOrNull { g -> g.values.any { it.providerId == offer.providerId } }
            ?: free.firstOrNull { g -> g.values.any { it.name.trim().equals(offer.name.trim(), ignoreCase = true) } }
            ?: LinkedHashMap<String?, Offer>().also(groups::add)
        group[device] = offer
    }
    return groups.map { ModelGroup(it.values.first().name, it) }
}

/** Where to run a model that's in [places]: on [wanted] if it's there, or else on this device, or one that answers. */
fun SwarmState.placeFor(places: List<String?>, wanted: String?): String? = when {
    wanted in places -> wanted
    null in places -> null
    else -> places.firstOrNull { reached[it] != false } ?: places.first()
}
