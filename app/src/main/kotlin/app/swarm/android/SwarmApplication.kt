package app.swarm.android

import android.app.Application
import app.swarm.core.ChatStore
import app.swarm.core.MessageState
import app.swarm.core.SwarmController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Holds the controller, so a reply outlives the screen. [ReplyService] keeps it going in the background. */
class SwarmApplication : Application() {
    val swarm: SwarmController by lazy {
        SwarmController(ChatStore(filesDir), KeystoreSecretStore(this), CoroutineScope(SupervisorJob() + Dispatchers.Default))
    }

    override fun onCreate() {
        super.onCreate()
        MainScope().launch {
            swarm.state.map { it.chats.values.any { chat -> chat.messages.any { m -> m.state == MessageState.STREAMING } } }
                .distinctUntilChanged()
                .collect { replying -> ReplyService.set(this@SwarmApplication, replying) }
        }
    }
}
