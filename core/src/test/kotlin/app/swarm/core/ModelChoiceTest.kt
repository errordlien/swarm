package app.swarm.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelChoiceTest {
    private val lumo = Provider("lumo", "Lumo", "https://lumo.example/v1")
    private val home = Provider("here", "Ollama", "http://localhost:11434/v1")
    private val phone = Device("ph", "Phone", "", listOf(Offer("lumo", "Lumo, renamed", listOf("lite", "max")), Offer("other", "Cloud", listOf("big"))))
    private val pc = Device("pc", "PC", "", listOf(Offer("there", "ollama ", listOf("qwen", "gemma")), Offer("second", "Ollama", listOf("tiny"))))
    private val state = SwarmState(settings = Settings(listOf(lumo, home), models = mapOf("lumo" to listOf("lite", "max"), "here" to listOf("qwen")), devices = listOf(phone, pc)))

    @Test fun `lists a model once, with every device that has it`() {
        val groups = state.modelGroups
        assertEquals(listOf("Lumo", "Ollama", "Cloud", "Ollama"), groups.map { it.name })
        val (first, ollama, cloud, second) = groups
        assertEquals(listOf("lite", "max"), first.models)
        assertEquals(listOf(null, "ph"), first.places("lite"))
        // The same service set up by hand on two devices has two ids.
        assertEquals(listOf("qwen", "gemma"), ollama.models)
        assertEquals(listOf(null, "pc") to listOf("pc"), ollama.places("qwen") to ollama.places("gemma"))
        assertEquals(ModelRef("there", "qwen", "pc"), ollama.on("pc", "qwen"))
        assertEquals(ModelRef("here", "qwen"), ollama.on(null, "qwen"))
        assertNull(cloud.on(null, "big"))
        assertEquals(listOf("tiny"), second.models)
    }

    @Test fun `runs it where asked, or says where else`() {
        val asleep = state.copy(reached = mapOf("ph" to false))
        assertEquals("pc", asleep.placeFor(listOf(null, "pc"), "pc"))
        assertNull(asleep.placeFor(listOf(null, "pc"), "ph"))
        assertEquals("pc", asleep.placeFor(listOf("ph", "pc"), null))
        // Never somewhere else on the quiet: picked for a device, it stays there even while that sleeps.
        assertEquals("ph", asleep.placeFor(listOf(null, "ph"), "ph"))
        assertEquals("ph", asleep.placeFor(listOf("ph"), null))
    }

    private val cloud = Provider("lumo", "Lumo", "https://lumo.example/v1")
    private val lan = Provider("nas", "NAS", "http://192.168.1.5:11434/v1")
    private val game = Device("game", "GAME", "", listOf(Offer("lumo", "Lumo", listOf("lite"), home = false), Offer("nas", "NAS", listOf("llama"), home = true), Offer("gpu", "Ollama", listOf("qwen"), home = true), Offer("own", "Custom", listOf("same"), home = true)))
    private val tab = Device("tab", "Tablet", "", listOf(Offer("lumo", "Lumo", listOf("lite"), home = false)))
    private val here = SwarmState(
        settings = Settings(listOf(cloud, lan, home, Provider("paid", "Custom", "https://paid.example/v1")), models = mapOf("nas" to listOf("llama"), "here" to listOf("qwen"), "paid" to listOf("same")), devices = listOf(tab, game)),
        withKey = setOf("lumo", "paid"),
    )

    @Test fun `runs a cloud model on the device in hand`() {
        val there = ModelRef("lumo", "lite", "game")
        assertEquals(ModelRef("lumo", "lite"), here.usable(there))
        // Not set up here: on the last one that ran it, unless that isn't answering.
        val bare = here.copy(settings = here.settings.copy(providers = emptyList()))
        assertEquals(there, bare.usable(there))
        assertEquals("tab", bare.copy(reached = mapOf("game" to false)).usable(there)?.device)
        assertEquals("game", bare.copy(reached = mapOf("game" to false, "tab" to false)).usable(there)?.device)
        // Its key is missing here.
        assertEquals("game", here.copy(withKey = emptySet()).usable(there)?.device)
        // It ran on a device that isn't linked any more.
        assertEquals(ModelRef("lumo", "lite"), here.usable(ModelRef("lumo", "lite", "gone")))
        assertNull(here.usable(ModelRef("nowhere", "lite", "gone")))
    }

    @Test fun `leaves a model at home on its machine, answering or not`() {
        val qwen = ModelRef("gpu", "qwen", "game")
        val off = here.copy(reached = mapOf("game" to false))
        assertEquals(qwen, here.usable(qwen))
        assertEquals(qwen, off.usable(qwen))
        assertEquals("GAME isn't answering, and qwen runs there. Open Swarm on it, or pick another model.", off.obstacle(qwen, null))
        assertNull(here.obstacle(qwen, null))
        // The same name, but this one costs money.
        assertEquals("game", off.usable(ModelRef("own", "same", "game"))?.device)
        // An older Swarm doesn't say that it's in the cloud.
        val older = off.copy(settings = off.settings.copy(devices = listOf(Device("game", "GAME", "", listOf(Offer("own", "Custom", listOf("same")))))))
        assertEquals("game", older.usable(ModelRef("own", "same", "game"))?.device)
        // A server on the network is as near to this device, until it's taken out of the house.
        val llama = ModelRef("nas", "llama", "game")
        assertNull(here.usable(llama)!!.device)
        assertEquals("game", here.copy(nearby = mapOf("nas" to false)).usable(llama)?.device)
    }

    @Test fun `runs only where it was told to`() {
        val lite = ModelRef("lumo", "lite")
        val off = here.copy(reached = mapOf("game" to false))
        assertEquals("game", off.usable(lite, "game")?.device)
        assertEquals(lite, here.usable(lite.copy(device = "game"), HERE))
        assertNull(here.usable(ModelRef("gpu", "qwen", "game"), "tab"))
        assertEquals("qwen isn't on Tablet, the only place this chat runs. Pick another model, or another place under Runs on.", here.obstacle(ModelRef("gpu", "qwen", "game"), "tab"))
        assertNull(here.usable(lite, "gone"))
        assertEquals("This chat only runs on a device that isn't linked to this one any more. Link it, or pick another place under Runs on.", here.obstacle(lite, "gone"))
    }

    @Test fun `keeps where a chat runs through an older Swarm`() {
        fun Conversation.shared() = ChatSync.run { shared("me") }
        val chat = Conversation("c", "C", 1, 1, model = ModelRef("lumo", "lite"), changedAt = 5, runsOn = HERE, runsOnAt = 4)
        assertEquals("me", chat.shared().runsOn)
        assertEquals(HERE to "me", ChatSync.run { chat.shared().local("me").runsOn to chat.shared().local("other").runsOn })
        // It said more there, and didn't know about this.
        val back = chat.shared().copy(changedAt = 9, runsOn = null, runsOnAt = 0)
        assertEquals("me", ChatSync.join(chat.shared(), back).runsOn)
        // Automatic again, by choice.
        assertNull(ChatSync.join(chat.shared(), back.copy(runsOnAt = 6)).runsOn)
        // A folder does it too, from before this existed.
        assertEquals("game" to HERE, chat.copy(runsOn = null, folder = "/x", model = ModelRef("lumo", "lite", "game")).tied to chat.copy(runsOn = null, folder = "/x").tied)
        assertNull(chat.copy(runsOn = null, model = ModelRef("lumo", "lite", "game")).tied)
    }

    @Test fun `a local provider is only used from the devices that have it`() {
        val gpu = Provider("gpu", "Ollama", "http://localhost:11434/v1", on = listOf("game"))
        val phone = SwarmState(settings = Settings(listOf(cloud, gpu), me = "ph", models = mapOf("gpu" to listOf("stale"))), withKey = setOf("lumo"))
        val qwen = ModelRef("gpu", "qwen")
        assertEquals(listOf("Lumo"), phone.modelGroups.map { it.name })
        assertEquals("qwen only runs on a device that isn't linked, and Swarm hasn't heard from there yet. Open Swarm on it, or pick another model.", phone.obstacle(qwen, null))
        val linked = phone.copy(settings = phone.settings.copy(devices = listOf(game)))
        assertEquals(ModelRef("gpu", "qwen", "game"), linked.usable(qwen))
        // On the one that has it.
        assertEquals(qwen, phone.copy(settings = phone.settings.copy(me = "game")).usable(qwen))
        // At home, whatever the address looks like.
        assertEquals(true, Provider("x", "X", "https://ai.example.com/v1", on = listOf("game")).home)
    }

    @Test fun `finds a provider by an id it had before`() {
        val one = SwarmState(settings = Settings(listOf(cloud.copy(was = listOf("old"))), models = mapOf("lumo" to listOf("lite")), devices = listOf(Device("tab", "Tablet", "", listOf(Offer("old", "Mine", listOf("lite"), home = false))))), withKey = setOf("lumo"))
        assertEquals(listOf(null, "tab"), one.modelGroups.single().devices)
        assertEquals(ModelRef("lumo", "lite"), one.usable(ModelRef("old", "lite")))
        assertEquals(ModelRef("lumo", "lite"), one.usable(ModelRef("old", "lite", "gone")))
        assertEquals(ModelRef("old", "lite", "tab"), one.usable(ModelRef("lumo", "lite"), "tab"))
    }

    @Test fun `leaves out hidden models, but still runs them`() {
        fun with(hidden: HiddenModels) = state.copy(settings = state.settings.copy(hiddenModels = mapOf("lumo" to hidden)))
        val some = with(HiddenModels().with("max", true))
        assertEquals(listOf("lite") to listOf("lite", "max"), some.modelGroups[0].run { shown to models })
        assertEquals("max", some.usable(ModelRef("lumo", "max"))?.model)
        val most = with(HiddenModels(all = true).with("max", false))
        assertEquals(listOf("max"), most.modelGroups[0].shown)
        assertEquals(true, most.settings.hides("lumo", "one that comes later"))
        assertEquals(HiddenModels(), HiddenModels().with("max", true).with("max", false))
    }

    @Test fun `a chat stays on the machine whose localhost it used`() {
        fun offer() = Offer("gpu", "Ollama", listOf("qwen"), home = true, own = true)
        val laptop = SwarmState(settings = Settings(listOf(Provider("gpu", "Ollama", "http://localhost:11434/v1", on = listOf("game", "lap"))), me = "lap", models = mapOf("gpu" to listOf("qwen")), devices = listOf(Device("game", "GAME", "", listOf(offer())))))
        val there = ModelRef("gpu", "qwen", "game")
        assertEquals(there, laptop.usable(there))
        assertEquals(there, laptop.copy(reached = mapOf("game" to false)).usable(there))
        assertEquals(ModelRef("gpu", "qwen"), laptop.usable(ModelRef("gpu", "qwen")))
    }

    @Test fun `two devices that change where a provider is don't undo each other`() {
        val first = Provider("a", "Ollama", "http://localhost:11434/v1", on = listOf("pc")).marked(null, 10)
        val laptop = first.copy(on = listOf("pc", "lap")).marked(first, 20)
        val desktop = first.copy(on = listOf("desk")).marked(first, 30)
        assertEquals(listOf("desk", "lap"), desktop.withPlaces(laptop).on)
        assertEquals(laptop.withPlaces(desktop), desktop.withPlaces(laptop))
        // Ticked again later.
        val again = desktop.copy(on = listOf("desk", "pc")).marked(desktop, 5)
        assertEquals(listOf("desk", "lap", "pc"), again.withPlaces(laptop).on)
    }
}
