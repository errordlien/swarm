package app.swarm.android

import android.app.Application
import app.swarm.core.ChatStore
import app.swarm.core.SwarmController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Holds the controller, so a reply keeps arriving while the screen is closed or rebuilt. */
class SwarmApplication : Application() {
    val swarm: SwarmController by lazy {
        SwarmController(ChatStore(filesDir), KeystoreSecretStore(this), CoroutineScope(SupervisorJob() + Dispatchers.Default))
    }
}
