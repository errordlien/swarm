package app.swarm.core

/**
 * What one screen is looking at, where several share a [SwarmController]: each
 * browser tab on a server has its own. In the apps there's only one screen, and
 * it's all in [SwarmState].
 */
data class Seat(
    val openId: String? = null,
    val projectId: String? = null,
    val solo: Boolean = false,
    val meeting: Boolean = false,
    val draftModel: ModelRef? = null,
    val draftFolder: String? = null,
    val draftRunsOn: String? = null,
) {
    /** Everything as it looks from here. What was open may have been deleted since. */
    fun view(s: SwarmState): SwarmState = s.copy(
        openId = openId?.takeIf(s.chats::containsKey), projectId = projectId?.takeIf { s.project(it) != null }, solo = solo, meeting = meeting,
        draftModel = draftModel, draftFolder = draftFolder, draftRunsOn = draftRunsOn,
    )

    companion object {
        fun of(s: SwarmState) = Seat(s.openId, s.projectId, s.solo, s.meeting, s.draftModel, s.draftFolder, s.draftRunsOn)
    }
}

/** What came of something done [SwarmController.from] a [seat], which may look at something else now. [problem] is for whoever sits there. */
class Seated<T>(val value: T, val seat: Seat, val problem: String?)
