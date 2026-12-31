package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/** Channels under Main: what Main sees of them, and the ones it makes. The model is made up. */
class ChannelsTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val secrets = object : SecretStore {
        @Volatile var text: String? = null
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }
    private lateinit var swarm: SwarmController
    private val script = ConcurrentHashMap<String, () -> MockResponse>()
    private val asked = ConcurrentLinkedQueue<String>()
    private val house = Project("channel-house", "House", "Keep the house running.")
    private val work = Project("channel-work", "Work", "The rollout.")

    private fun says(text: String) = MockResponse(body = "data: {\"choices\":[{\"delta\":{\"content\":${JsonPrimitive(text)}},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
    private fun uses(vararg calls: Pair<String, String>) = MockResponse(
        body = calls.withIndex().joinToString("") { (i, c) -> "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":$i,\"id\":\"c$i\",\"function\":{\"name\":\"${c.first}\",\"arguments\":${JsonPrimitive(c.second)}}}]}}]}\n\n" } +
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n",
    )
    private suspend fun until(test: (SwarmState) -> Boolean) = withTimeout(15_000) { swarm.state.first(test) }
    private fun chat(id: String) = swarm.state.value.coordinator(id)!!
    private fun names() = swarm.state.value.channels.map { it.name }
    private fun tools(request: String) = ((parse(request) as JsonObject)["tools"] as JsonArray).map { ((it as JsonObject)["function"] as JsonObject).text("name") }
    private suspend fun say(id: String, text: String): Message {
        swarm.openChannel(id)
        assertTrue(swarm.send(text))
        until { !it.replying && it.open!!.path().let { p -> p.size > 1 && p[p.size - 2].text == text } }
        return chat(id).path().last()
    }

    @Before fun begin() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath.endsWith("/models")) return MockResponse(body = """{"data":[{"id":"m1"}]}""")
                val body = request.body!!.utf8()
                asked += body
                val last = ((parse(body) as JsonObject)["messages"] as JsonArray).last() as JsonObject
                return script.entries.filter { it.key in last.text("content").orEmpty() }.maxByOrNull { it.key.length }?.value?.invoke() ?: says("ok")
            }
        }
        server.start()
        swarm = SwarmController(ChatStore(folder.root), secrets, scope, runsWatches = true, usualName = "PC")
        until { it.loaded }
        val provider = Provider(name = "Home", baseUrl = server.url("/v1").toString())
        swarm.saveProvider(provider, "secret")
        swarm.pickModel(ModelRef(provider.id, "m1"))
        swarm.saveProject(house)
        swarm.saveProject(work)
    }

    @After fun end() {
        scope.cancel()
        server.close()
    }

    @Test fun `Main reads the others, and they only see themselves`() = runBlocking {
        script["The plumber"] = { says("Noted.") }
        say(house.id, "The plumber quoted 640 dollars")
        assertFalse(tools(asked.last()).any { it in CHANNEL_TOOLS })
        assertTrue("You only see this channel" in asked.last() && "The rollout." !in asked.last())

        script["How much"] = { uses("search_channels" to """{"words":"plumber quote"}""", "read_channel" to """{"channel":"work"}""") }
        val reply = say(MAIN_CHANNEL.id, "How much was the plumber?")
        assertTrue(tools(asked.last()).containsAll(CHANNEL_TOOLS))
        assertTrue("The channels:\\n- House: Keep the house running. Last used" in asked.last())
        assertTrue("The channels:" in asked.last() && "Not used yet." in asked.last())
        val (found, read) = reply.steps.single().calls
        assertTrue(found.result!!, found.result!!.startsWith("## House (channel-house)\n[1] The person, ") && "640 dollars" in found.result!!)
        assertTrue(read.result!!, "Purpose: The rollout." in read.result!! && "Nothing has been said" in read.result!!)
        assertEquals(setOf(house.id, work.id), reply.channelsRead())
    }

    @Test fun `Main makes a channel when asked, with what it needs to know`() = runBlocking {
        script["Split"] = { uses("create_channel" to """{"name":"Car","purpose":"Selling the car.","emoji":"🚗","notes":"The Mazda, asking 9000."}""", "create_channel" to """{"name":"car","purpose":"Again"}""") }
        val calls = say(MAIN_CHANNEL.id, "Split the car out").steps.single().calls
        // Nothing from outside is in the chat, so there was no need to ask.
        assertEquals(listOf(CallState.DONE, CallState.FAILED), calls.map { it.state })
        assertEquals(listOf("Main", "Car", "House", "Work"), names())
        val car = swarm.state.value.channels[1]
        assertEquals(car.id, calls[0].channel()!!.id)
        assertEquals("Selling the car." to "🚗", car.instructions to car.icon)
        val note = chat(car.id).path().single()
        assertTrue(note.fromMain && note.fromTeam && !note.fromWatch)

        say(car.id, "What do you know?")
        assertTrue("The AI in Main wrote this" in asked.last() && "The Mazda, asking 9000." in asked.last())
        assertTrue(asked.last().contains("Selling the car."))
    }

    @Test fun `making a channel needs a yes once something from outside is in the chat`() = runBlocking {
        script["Look"] = { uses("read_channel" to """{"channel":"House"}""") }
        say(MAIN_CHANNEL.id, "Look at the house")
        script["Make"] = { uses("create_channel" to """{"name":"Car","purpose":"Selling the car."}""") }
        swarm.send("Make one for the car")
        val asking = until { s -> s.coordinator(MAIN_CHANNEL.id)!!.path().last().steps.any { it.calls.single().asking } }.coordinator(MAIN_CHANNEL.id)!!.path().last()
        assertEquals(3, names().size)
        swarm.answer(asking, 0, 0, Answer.ONCE)
        until { !it.replying }
        assertEquals(4, names().size)
    }

    @Test fun `a suggested channel is only made once the person takes it`() = runBlocking {
        script["Quotes"] = { uses("suggest_channel" to """{"name":"Garden","purpose":"The new beds.","why":"It keeps coming up.","notes":"Clay soil."}""") }
        val idea = say(MAIN_CHANNEL.id, "Quotes for soil?").steps.single().calls.single().channel()!!
        assertEquals("It keeps coming up.", idea.why)
        assertEquals(3, names().size)
        swarm.makeChannel(idea)
        swarm.makeChannel(idea)
        assertEquals(listOf("Main", "Garden", "House", "Work"), names())
        assertEquals("Clay soil.", chat(idea.id).path().single().text)
        // Deleted is deleted.
        swarm.deleteChannel(idea.id)
        swarm.makeChannel(idea)
        assertEquals(3, names().size)
    }

    @Test fun `a watch in Main can look in the channels, and nothing more`() = runBlocking {
        say(house.id, "Rates are due Friday")
        script["Sum up"] = { uses("read_channel" to """{"channel":"House"}""") }
        swarm.saveWatch(MAIN_CHANNEL.id, Watch("w1", "Sum up", "Sum up the channels", Plan("2026-12-31T09:00", Repeat.DAILY), "UTC", ""), runNow = true)
        until { s -> s.coordinator(MAIN_CHANNEL.id)?.messages.orEmpty().any { it.fromWatch } }
        assertTrue("Rates are due Friday" in asked.last())
        assertEquals(setOf(READ_CHANNEL, SEARCH_CHANNELS), tools(asked.last()).filterTo(HashSet()) { it in TEAM_TOOLS })
    }

    @Test fun `Main sets up and changes watches in any channel, also one it just made`() = runBlocking {
        val when_ = """"start":"2099-01-01T07:00","repeat":"daily""""
        script["Watch"] = {
            uses(
                "add_watch" to """{"title":"Bills","task":"Check the bills","channel":"house",$when_}""",
                "create_channel" to """{"name":"Car","purpose":"Selling the car."}""",
                "add_watch" to """{"title":"Ads","task":"Check the ads","channel":"Car",$when_}""",
                "add_watch" to """{"title":"Here","task":"Check here",$when_}""",
                "add_watch" to """{"title":"Lost","task":"Check nothing","channel":"Boat",$when_}""",
            )
        }
        val calls = say(MAIN_CHANNEL.id, "Watch it all").steps.single().calls
        assertEquals(calls.map { it.result }.toString(), listOf(true, true, true, true, false), calls.map { it.state == CallState.DONE })
        fun watches(name: String) = swarm.state.value.channels.first { it.name == name }.watching
        assertEquals(listOf("Here", "Ads", "Bills", null), listOf("Main", "Car", "House", "Work").map { watches(it).singleOrNull()?.title })

        val id = watches("House").single().id
        script["Pause the bills"] = { uses("list_watches" to "{}", "change_watch" to """{"watch":"$id","action":"pause"}""") }
        val (list, change) = say(MAIN_CHANNEL.id, "Pause the bills").steps.single().calls
        assertTrue(list.result!!, "[$id] In House: Bills" in list.result!!)
        assertEquals("Bills, in House", change.about)
        assertTrue(watches("House").single().paused && !watches("Main").single().paused)
    }

    @Test fun `a channel sets up its own watches, and only there`() = runBlocking {
        script["Watch"] = { uses("add_watch" to """{"title":"Bills","task":"Check the bills","channel":"Work","start":"2099-01-01T07:00","repeat":"daily"}""") }
        say(house.id, "Watch the bills")
        assertEquals(listOf(house.id), swarm.state.value.channels.filter { it.watching.isNotEmpty() }.map { it.id })
    }

    @Test fun `long channels are read a part at a time`() = runBlocking {
        val said = (1..60).map { Message("m$it", if (it == 1) null else "m${it - 1}", if (it % 2 == 1) Role.USER else Role.ASSISTANT, "Number $it. ".padEnd(1_000, 'x'), createdAt = it.toLong()) }
        val all = shared(listOf(house to Conversation(house.coordinatorId, "House", 1, 1, said, "m60", projectId = house.id)), { TeamWatch(it.id, it.title, "", "", it.task, "") }) { "then" }
        val read = channelTools(all, true, { _, _ -> null }) {}.first { it.name == READ_CHANNEL }
        suspend fun page(before: Int?) = read.run(parse("""{"channel":"House"${before?.let { ",\"before\":$it" }.orEmpty()}}""") as JsonObject).text
        val first = page(null)
        assertTrue("[60] The AI there" in first && "There's more before [37]." in first && "[36]" !in first)
        assertTrue("[36]" in page(37) && "[13]" in page(37))
        assertTrue("[1] The person" in page(13) && "There's more" !in page(13))
        assertTrue("nothing before" in page(1))
    }

    @Test fun `gets on with older Swarms`() {
        val main = Team(emptyList(), listOf("m1"), channel = true, behind = "Laptop")
        assertTrue("Laptop needs the newest Swarm" in main.forModel())
        val old = Json.decodeFromString(Team.serializer(), """{"threads":[],"models":["m1"],"channel":true}""")
        assertNull(old.channels)
        assertFalse(teamTools("m", old).any { it.name in CHANNEL_TOOLS })
    }
}
