package app.swarm.server

import app.swarm.core.Repeat
import app.swarm.core.Plan
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

internal val testEnv = mapOf(
    "SWARM_SERVER_NAME" to "hive.example", "SWARM_PUBLIC_URL" to "https://matrix.hive.example", "SWARM_SYNAPSE_URL" to "http://synapse:8008", "SWARM_MAS_URL" to "http://mas:8080",
    "SWARM_HONEYCOMB_URL" to "http://honeycomb:8080", "SWARM_AS_TOKEN" to "a".repeat(40), "SWARM_HS_TOKEN" to "h".repeat(40), "SWARM_ADMIN_TOKEN" to "m".repeat(40), "SWARM_KEY" to "k".repeat(40), "TZ" to "Australia/Brisbane",
)

class PartsTest {
    @get:Rule val folder = TemporaryFolder()
    private val brisbane = ZoneId.of("Australia/Brisbane")
    private val sydney = ZoneId.of("Australia/Sydney")

    private fun Plan.after(time: String, zone: ZoneId = brisbane, count: Int = 1): List<String> {
        var at = LocalDateTime.parse(time).atZone(zone).toInstant()
        return List(count) { next(at, zone)?.also { n -> at = n }?.atZone(zone)?.toLocalDateTime().toString() }
    }

    @Test fun `works out when a task is next`() {
        assertEquals(listOf("2026-12-31T07:00", "null"), Plan("2026-12-31T07:00").after("2026-12-30T09:00", count = 2))
        assertEquals(listOf("2027-01-02T07:00", "2027-01-05T07:00"), Plan("2026-12-30T07:00", Repeat.DAILY, 3).after("2026-12-30T07:00", count = 2))
        assertEquals(listOf("2027-01-01T07:00", "2027-01-04T07:00", "2027-01-08T07:00"), Plan("2026-12-30T07:00", Repeat.WEEKLY, 1, setOf(DayOfWeek.MONDAY, DayOfWeek.FRIDAY)).after("2026-12-30T08:00", count = 3))
        // Every second week, counted from the week it starts in.
        assertEquals(listOf("2026-12-30T07:00", "2027-01-13T07:00"), Plan("2026-12-30T07:00", Repeat.WEEKLY, 2).after("2026-12-01T08:00", count = 2))
        // The 31st in a short month is its last day, and then the 31st again.
        assertEquals(listOf("2027-02-28T07:00", "2027-03-31T07:00"), Plan("2026-12-31T07:00", Repeat.MONTHLY).after("2027-01-31T07:00", count = 2))
        assertEquals(listOf("2026-12-30T10:00", "2026-12-30T10:45"), Plan("2026-12-30T08:30", Repeat.MINUTES, 45).after("2026-12-30T09:15", count = 2))
        // Years behind, without counting every one.
        assertEquals(listOf("2199-01-01T07:00"), Plan("2001-01-01T07:00", Repeat.DAILY).after("2198-12-31T08:00"))
    }

    @Test fun `keeps to the clock on the wall when it changes`() {
        assertEquals(listOf("2026-10-03T07:00", "2026-10-04T07:00"), Plan("2026-10-01T07:00", Repeat.DAILY).after("2026-10-02T08:00", sydney, 2))
        // 2:30 doesn't exist that night.
        assertEquals(listOf("2026-10-04T03:30", "2026-10-05T02:30"), Plan("2026-10-01T02:30", Repeat.DAILY).after("2026-10-03T08:00", sydney, 2))
    }

    @Test fun `says plans in words and turns down bad ones`() {
        assertEquals("Every weekday at 7:30 am", Plan("2026-12-30T07:30", Repeat.WEEKLY, 1, DayOfWeek.entries.take(5).toSet()).words())
        assertEquals("Every 2 weeks, on Monday and Friday, at 5:00 pm", Plan("2026-12-30T17:00", Repeat.WEEKLY, 2, setOf(DayOfWeek.FRIDAY, DayOfWeek.MONDAY)).words())
        assertEquals("Once, on Thursday 31 December 2026 at 7:30 am", Plan("2026-12-31T07:30").words())
        assertEquals("Every 2 hours", Plan("2026-12-31T07:30", Repeat.MINUTES, 120).words())
        assertNotNull(Plan("tomorrow").problem())
        assertNotNull(Plan("2026-12-31T07:30", Repeat.MINUTES, 5).problem())
        assertNull(Plan("2026-12-31T07:30", Repeat.MINUTES, 15).problem())
        assertEquals(DayOfWeek.THURSDAY, Plan.day("thu"))
    }

    @Test fun `keeps away from the server's own places and, unless allowed, the home network`() {
        fun rules(home: Boolean) = Rules(Config.read(testEnv + ("SWARM_HOME_NETWORK" to if (home) "1" else "0"))) { listOf(InetAddress.getByName("172.20.0.5") to 16) }
        val never = listOf("127.0.0.1", "0.0.0.0", "169.254.169.254", "172.20.3.4", "224.0.0.1", "255.255.255.255", "::1", "::", "fe80::1", "::ffff:127.0.0.1", "64:ff9b::a9fe:a9fe", "2002:7f00:1::", "::7f00:1", "198.18.0.1")
        val home = listOf("192.168.1.20", "10.0.0.1", "172.21.0.1", "100.100.1.1", "fd00::1", "64:ff9b::c0a8:1", "2002:c0a8:101::")
        val fine = listOf("1.1.1.1", "2606:4700:4700::1111", "172.32.0.1", "100.128.0.1", "64:ff9b::101:101")
        never.forEach { assertNotNull(it, rules(true).refuse(InetAddress.getByName(it))) }
        home.forEach { assertNull(it, rules(true).refuse(InetAddress.getByName(it))); assertNotNull(it, rules(false).refuse(InetAddress.getByName(it))) }
        fine.forEach { assertNull(it, rules(false).refuse(InetAddress.getByName(it))) }
    }

    @Test fun `goes to the homeserver the short way, and nowhere else`() {
        val rules = Rules(Config.read(testEnv)) { emptyList() }
        fun to(url: String) = rules.shortcut(url.toHttpUrl())?.toString()
        assertEquals("http://mas:8080/_matrix/client/v3/login", to("https://matrix.hive.example/_matrix/client/v3/login"))
        assertEquals("http://mas:8080/_matrix/client/v3/login/sso/redirect?x=1", to("https://matrix.hive.example/_matrix/client/v3/login/sso/redirect?x=1"))
        assertEquals("http://synapse:8008/_matrix/client/v3/sync", to("https://matrix.hive.example/_matrix/client/v3/sync"))
        assertEquals("http://honeycomb:8080/_honeycomb/client/v1/info", to("https://matrix.hive.example/_honeycomb/client/v1/info"))
        for (no in listOf("https://matrix.hive.example/_synapse/admin/v1/users", "https://matrix.hive.example/_honeycomb/swarm/", "https://matrix.hive.example/", "https://matrix.hive.example:8448/_matrix/client/v3/sync", "https://elsewhere.example/_matrix/client/v3/sync"))
            assertNull(no, to(no))
        assertNull(to("https://matrix.hive.example/_matrix/client/../../_synapse/admin/v1/users"))
        assertNull(to("https://matrix.hive.example/_matrix/client/%2e%2e/%2e%2e/_synapse/admin/v1/users"))
    }

    @Test fun `writes what models say as safe HTML`() {
        assertEquals("<p>a <strong>b</strong> &lt;script&gt; <a href=\"https://x.y/?a=1&amp;b=2\">l</a></p>", html("a **b** <script> [l](https://x.y/?a=1&b=2)"))
        assertEquals("<ul><li>a<ul><li>b</li></ul></li><li>c</li></ul><ol><li>d</li></ol>", html("- a\n  - b\n- c\n\n1. d"))
        assertEquals("<p>x</p>", html("[x](javascript:alert)"))
        assertEquals("<p>&quot;&#39;</p>", html("\"'"))
        assertEquals("<pre><code class=\"language-js\">&lt;b&gt;</code></pre>", html("```js\n<b>\n```"))
        assertEquals("<pre><code>x</code></pre>", html("```\"onload=\nx\n```"))
    }

    @Test fun `cuts long answers without breaking code`() {
        val long = (1..400).joinToString("\n") { "line $it of a long answer" }
        val all = parts("Intro\n\n```kt\n$long\n```\n\nEnd", 4_000)
        assertTrue(all.size > 2 && all.all { it.length <= 4_000 && Regex("```").findAll(it).count() % 2 == 0 })
        (1..400).forEach { n -> assertEquals(1, all.count { Regex("\\bline $n of").containsMatchIn(it) }) }
        assertEquals(30_000, parts("x".repeat(30_000)).sumOf { p -> p.count { it == 'x' } })
    }

    @Test fun `each person's files open only with their own key`() {
        val sealed = Sealed(folder.root, personKey("master", "@a:x"))
        sealed.file("keys").write("secret")
        assertEquals("secret", Sealed(folder.root, personKey("master", "@a:x")).file("keys").read())
        assertNull(sealed.file("nothing").read())
        assertTrue("secret" !in File(folder.root, "keys").readBytes().decodeToString())
        assertThrows(Exception::class.java) { Sealed(folder.root, personKey("master", "@b:x")).file("keys").read() }
        assertThrows(Exception::class.java) { Sealed(folder.root, personKey("other", "@a:x")).file("keys").read() }
        File(folder.root, "keys").copyTo(File(folder.root, "person"))
        assertThrows(Exception::class.java) { sealed.file("person").read() }
    }

    @Test fun `links work once and not for long, and sessions end`() {
        var now = 0L
        val tickets = Tickets { now }
        val first = tickets.make("@a:x")
        assertEquals("@a:x", tickets.use(first))
        assertNull(tickets.use(first))
        val second = tickets.make("@a:x")
        now = 11 * 60_000
        assertNull(tickets.use(second))

        val file = File(folder.root, "sessions")
        val token = Sessions(file) { now }.start("@a:x")
        assertTrue(token !in file.readText())
        val sessions = Sessions(file) { now }
        assertEquals("@a:x", sessions.who(token))
        now += 31L * 86_400_000
        assertNull(sessions.who(token))
        val again = sessions.start("@a:x")
        assertNotEquals(token, again)
        sessions.endAll("@a:x")
        assertNull(sessions.who(again))
    }

    @Test fun `won't start with a weak or missing secret`() {
        assertThrows(IllegalStateException::class.java) { Config.read(testEnv - "SWARM_KEY") }
        assertThrows(IllegalStateException::class.java) { Config.read(testEnv + ("SWARM_KEY" to "short")) }
        assertEquals("https://matrix.hive.example/_honeycomb/swarm/", Config.read(testEnv).page)
    }
}
