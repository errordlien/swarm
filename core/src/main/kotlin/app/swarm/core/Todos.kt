package app.swarm.core

import kotlinx.serialization.Serializable

/** Something to do, on the list the person shares with their AI. Each project and channel has its own, and Main's is the general one. */
@Serializable
data class Todo(
    val id: String = newId().take(12),
    val text: String,
    val notes: String = "",
    val state: State = State.OPEN,
    /** Like 2027-01-31, or blank. */
    val due: String = "",
    /** The chat whose AI wrote it, or blank for the person. */
    val chat: String = "",
    /** That chat had something from the web in it, and the person hasn't taken this over yet. */
    val web: Boolean = false,
    val madeAt: Long = 0,
    /** When anything here last changed. */
    val at: Long = 0,
    /** Only kept so that linked devices take it out too. */
    val gone: Boolean = false,
) {
    @Serializable
    enum class State { /** The AI thinks it's worth doing, and the person hasn't said so yet. */ SUGGESTED, OPEN, /** Saved for later. */ LATER, DONE }

    /** Whether it's to be done by [today] or before, and isn't. */
    fun isDue(today: String) = state == State.OPEN && due.isNotEmpty() && due <= today

    companion object {
        const val MAX_TEXT = 300
        const val MAX_NOTES = 4_000
        /** On one list. */
        const val MOST = 300
        internal val DAY = Regex("\\d{4}-\\d{2}-\\d{2}")

        internal fun day(text: String): String? = text.trim().take(10).takeIf { DAY.matches(it) && runCatching { java.time.LocalDate.parse(it) }.isSuccess }
    }
}

/** What's on the list, without what was taken off it. */
val Project.todoList: List<Todo> get() = if (deleted) emptyList() else todos.filter { !it.gone }

internal fun joinTodos(a: List<Todo>, b: List<Todo>): List<Todo> = if (a == b) a else (a + b).groupBy { it.id }.toSortedMap().values.map { copies -> copies.maxWith(compareBy({ it.at }, { it.toString() })) }

/** Puts [todo] on the list, or changes the one with its id. When it's full, what was done longest ago makes room. */
internal fun Project.keeping(todo: Todo): Project {
    val rest = todos.filter { it.id != todo.id }
    val over = rest.count { !it.gone } + 1 - Todo.MOST
    val old = if (over <= 0) emptySet() else rest.filter { !it.gone && it.state == Todo.State.DONE }.sortedBy { it.at }.take(over).map { it.id }.toSet()
    return copy(todos = rest.map { if (it.id in old) it.taken(todo.at) else it } + todo)
}

/** What's left of it, for devices that still have it. */
internal fun Todo.taken(now: Long) = Todo(id, "", at = maxOf(now, at + 1), gone = true)

/** Everything on any list, the soonest due first, with where it's from. */
fun SwarmState.allTodos(): List<Pair<Project, Todo>> = all.flatMap { p -> p.todoList.map { p to it } }
    .sortedWith(compareBy({ it.second.due.ifEmpty { "9" } }, { -it.second.madeAt }, { it.second.id }))
