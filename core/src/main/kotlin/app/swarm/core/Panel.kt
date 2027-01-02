package app.swarm.core

import kotlinx.serialization.Serializable

/*
 * What's beside a chat that works on code. The screens ask whatever does the
 * work here, one question at a time, and it has everything they show.
 */

enum class PullAct { LOOK, FIX, MERGE, FORGET, FIXES, NO_FIXES, MERGES, NO_MERGES }

/** A question from the panel, or something pressed in it. */
@Serializable
sealed interface PanelAsk {
    @Serializable data class Pull(val act: PullAct, val repository: String, val number: Int) : PanelAsk
}

@Serializable
sealed interface PanelAnswer {
    @Serializable data object Done : PanelAnswer
}
