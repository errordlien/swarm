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
}
