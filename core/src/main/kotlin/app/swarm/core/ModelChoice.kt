package app.swarm.core

/** A provider's models, each once, however many of the person's devices have them. */
class ModelGroup(
    val name: String,
    /** By device, with null for this one, which comes first. */
    internal val offers: Map<String?, Offer>,
    private val hides: (Offer, String) -> Boolean = { _, _ -> false },
) {
    val models: List<String> by lazy { offers.values.flatMap { it.models }.distinct() }

    /** [models] without the ones the person hid. */
    val shown: List<String> by lazy { models.filter { model -> offers.values.none { hides(it, model) } } }

    val devices: List<String?> get() = offers.keys.toList()

    /** Where [model] can run. */
    fun places(model: String): List<String?> = offers.filterValues { model in it.models }.keys.toList()

    /** [model] on [device], even if it isn't listed there, or null if that device doesn't have this provider. */
    fun on(device: String?, model: String): ModelRef? = offers[device]?.let { ModelRef(it.providerId, model, device) }

    fun has(ref: ModelRef): Boolean = offers[ref.device]?.providerId == ref.providerId
}

/** Everything there is to pick from. A provider on several devices is one group, by its id if settings were synced, or else its name. */
val SwarmState.modelGroups: List<ModelGroup> get() {
    val all = settings.offers.map { null to it } + settings.devices.flatMap { d -> d.offers.map { d.id to it } }
    val groups = mutableListOf<LinkedHashMap<String?, Offer>>()
    all.forEach { (device, offer) ->
        // Two of the same name on one device are different things.
        val free = groups.filter { device !in it }
        val group = free.firstOrNull { g -> g.values.any { settings.idNow(it.providerId) == settings.idNow(offer.providerId) } }
            ?: free.firstOrNull { g -> g.values.any { it.name.trim().equals(offer.name.trim(), ignoreCase = true) } }
            ?: LinkedHashMap<String?, Offer>().also(groups::add)
        group[device] = offer
    }
    return groups.map { ModelGroup(it.values.first().name, it) { offer, model -> settings.hides(offer.providerId, model) } }
}

/** What this device can run, as it tells the others. */
internal val Settings.offers: List<Offer> get() = near.map { Offer(it.id, it.name, models[it.id].orEmpty(), it.home, isThisDevice(it.baseUrl)) }

/** Where to run a model that's in [places]: on [wanted] if it's there, or else on this device, or one that answers. */
fun SwarmState.placeFor(places: List<String?>, wanted: String?): String? = when {
    wanted in places -> wanted
    null in places -> null
    else -> places.firstOrNull { reached[it] != false } ?: places.first()
}

private fun SwarmState.same(one: String, other: String) = one == other || settings.idNow(one) == settings.idNow(other)

/** The models [ref] is one of. If its device isn't linked any more, the same provider somewhere else will do. */
private fun SwarmState.groupOf(ref: ModelRef): Pair<ModelGroup, Offer>? {
    val groups = modelGroups
    groups.firstOrNull { it.has(ref) }?.let { return it to it.offers.getValue(ref.device) }
    return groups.firstNotNullOfOrNull { g -> (g.offers[ref.device]?.takeIf { same(it.providerId, ref.providerId) } ?: g.offers.values.firstOrNull { same(it.providerId, ref.providerId) })?.let { g to it } }
}

/**
 * [ref] where it's best run, or null if no device has it any more. In the cloud
 * it makes no difference to the answer, so that's this device if it can. A model
 * at home stays on the machine that has it, answering or not: another machine's
 * is another model, and one in the cloud costs money.
 */
internal fun SwarmState.automatic(ref: ModelRef): ModelRef? {
    val (group, was) = groupOf(ref) ?: return null
    // An older Swarm doesn't say, and then it's taken to be at home.
    val cloud = was.home == false
    // Each machine's localhost is its own, though they may share a place in the list.
    val stays = was.own && group.offers[ref.device] === was
    val places = group.offers.filter { (device, offer) ->
        if (stays) offer === was else (device == ref.device && offer === was) || if (same(offer.providerId, was.providerId)) cloud || ref.model in offer.models
        // Set up by hand on both, so only the name says that they're the same.
        else cloud && offer.home == false && ref.model in offer.models
    }
    fun ready(device: String?): Boolean = when {
        // It's the server that has to reach it, and only that knows if it can.
        device != null && home != null -> true
        device != null -> reached[device] != false
        cloud -> places.getValue(null).providerId in withKey
        else -> nearby[places.getValue(null).providerId] != false
    }
    val place = when {
        places.isEmpty() -> return null
        // That's where the work is done, so it needn't come back here for it.
        cloud && home != null && home!!.id in places -> home!!.id
        null in places && ready(null) -> null
        ref.device != null && ref.device in places && ready(ref.device) -> ref.device
        else -> places.keys.filterNotNull().let { others -> others.firstOrNull { reached[it] == true } ?: others.firstOrNull(::ready) } ?: if (cloud && null in places) null else if (ref.device in places) ref.device else places.keys.first()
    }
    return group.on(place, ref.model)?.copy(effort = ref.effort)
}

/** [ref] on this one [device], or null if it isn't there. */
private fun SwarmState.only(ref: ModelRef, device: String?): ModelRef? {
    val (group, was) = groupOf(ref) ?: return null
    return group.on(device, ref.model)?.takeIf { same(it.providerId, was.providerId) || ref.model in group.offers.getValue(device).models }?.copy(effort = ref.effort)
}

/** [ref] on the device it's [tied] to, or where it's best run if it isn't, or null if it can't be. A server that does the work gets its models from anywhere, and then that's only about files. */
fun SwarmState.usable(ref: ModelRef?, tied: String? = null): ModelRef? = when (tied.takeIf { !central }) {
    null -> ref?.let(::automatic)
    else -> ref?.let { only(it, tied!!.takeIf { t -> t != HERE }) }
}

/** What was picked, the way this device says it, or null if nothing was. */
fun SwarmState.here(pick: ModelPick?): ModelRef? = pick?.model?.let { if (it.device == settings.me) it.copy(device = null) else it }

/** What [project]'s coordinator runs on: what was set for it, or else what was last picked in its chat. */
fun SwarmState.coordinatorModel(project: Project): ModelRef? = here(project.picks[Project.COORDINATOR]) ?: coordinator(project.id)?.model ?: settings.model

/** What was set for [project]'s threads, or null if they run on what the coordinator does. */
fun SwarmState.threadPick(project: Project): ModelRef? = project.picks[Project.THREADS].let { pick ->
    // Before there was this setting, the first of the models for threads was the usual one.
    if (pick == null) settings.threadModels[project.id]?.firstOrNull() else here(pick)
}

/** What [project]'s threads run on, unless one has its own. */
fun SwarmState.threadDefault(project: Project): ModelRef? = threadPick(project) ?: coordinatorModel(project)

/** What was picked for [chat], there or in its project. It may not be there now. */
fun SwarmState.pickedFor(chat: Conversation): ModelRef? {
    val project = project(chat.projectId) ?: return chat.model
    return when {
        chat.isCoordinator -> here(project.picks[Project.COORDINATOR]) ?: chat.model
        chat.isThread && chat.follows -> threadDefault(project) ?: chat.model
        else -> chat.model
    }
}

/** What [project]'s watches run on unless one has its own: what was set for them, or else what its chat runs on. */
fun SwarmState.watchDefault(project: Project): ModelRef? = here(project.picks[Project.WATCHES]) ?: coordinatorModel(project)

/** What [watch] runs on. It may not be there now, see [usable] and [obstacle]. */
fun SwarmState.watchModel(project: Project, watch: Watch): ModelRef? = here(watch.pick) ?: watchDefault(project)

/** What a chat runs on now. */
fun SwarmState.modelOf(chat: Conversation): ModelRef? = usable(pickedFor(chat), chat.tied)

/** A device's name, for the person, even if it isn't linked any more. */
fun SwarmState.nameOf(device: String): String =
    if (device == HERE) "this device" else (settings.devices.firstOrNull { it.id == device }?.name ?: settings.known.firstOrNull { it.id == device }?.name)?.let(::visible) ?: "a device that isn't linked"

/** The devices a local model was set up for. */
private fun SwarmState.elsewhere(ref: ModelRef): List<String>? = settings.providers.firstOrNull { it.id == settings.idNow(ref.providerId) }?.on

/** Why [ref] can't be run now, or null if nothing's known to be in the way. */
fun SwarmState.obstacle(ref: ModelRef?, tied: String?): String? {
    if (ref == null) return null
    val model = usable(ref, tied)
    val home = home
    return when {
        home != null && reached[home.id] == false -> "${nameOf(home.id)} isn't answering, and it does the work. " + if (shutOut) "It's closed with a key from your Matrix account that this device doesn't have. Verify this device in Settings, under Account and sync." else "Check that it's on, and that this device is online. If it just restarted, it's back in a moment."
        home != null && model != null && model.device != null -> null
        model == null && tied != null && tied != HERE && settings.devices.none { it.id == tied } -> "This chat only runs on ${nameOf(tied)}${if (settings.known.any { it.id == tied }) ", which isn't linked to this device now" else " to this one any more"}. Link it, or pick another place under Runs on."
        model == null && tied != null -> "${ref.model} isn't on ${nameOf(tied)}, the only place this chat runs. Pick another model, or another place under Runs on."
        model == null && !elsewhere(ref).isNullOrEmpty() -> "${ref.model} only runs on ${elsewhere(ref)!!.joinToString(" or ") { nameOf(it) }}, and Swarm hasn't heard from there yet. Open Swarm on it, or pick another model."
        model == null -> "${ref.model} isn't set up on any device this one can use. Pick another model."
        model.device != null && reached[model.device] == false -> "${nameOf(model.device)} isn't answering, and ${ref.model} runs there. Open Swarm on it, or pick another model."
        model.device == null && nearby[model.providerId] == false -> "The server ${ref.model} runs on isn't answering. Start it, or pick another model."
        else -> null
    }
}

/** What picking [model] from [group] comes to: where it was, if it's the one that's [picked] already, or else where it's best run. Null if the chat is [tied] to a device without it. */
fun SwarmState.choice(group: ModelGroup, model: String, picked: ModelRef? = null, tied: String? = null): ModelRef? {
    val ref = picked?.takeIf { group.has(it) && it.model == model } ?: group.on(placeFor(group.places(model).ifEmpty { group.devices }, null), model)
    return usable(ref, tied)?.copy(effort = picked?.effort.orEmpty())
}

/** Whether [ref]'s provider takes no notice of its effort. Claude's own address has it that way for apps made for OpenAI's. */
fun SwarmState.ignoresEffort(ref: ModelRef): Boolean = settings.provider(ref.providerId)?.baseUrl?.let(::ignoresEffort) == true
internal fun ignoresEffort(baseUrl: String) = baseUrl.startsWith("https://api.anthropic.com/")
