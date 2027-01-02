package app.swarm.android

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import app.swarm.BuildConfig
import app.swarm.core.ChatException
import app.swarm.core.ChatStore
import app.swarm.core.FolderPlaces
import app.swarm.core.LocalCode
import app.swarm.core.SwarmController
import app.swarm.core.UpdateState
import app.swarm.core.Updater
import computer.iroh.IrohAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import kotlin.concurrent.thread

/** Holds the controller, so a reply outlives the screen. [ReplyService] keeps it going in the background. */
class SwarmApplication : Application() {
    val swarm: SwarmController by lazy {
        SwarmController(ChatStore(filesDir, { KeystoreSecretStore(this, it) }), KeystoreSecretStore(this, "keys.bin"), CoroutineScope(SupervisorJob() + Dispatchers.Default), usualName = Build.MODEL, places = FolderPlaces({ TreeFiles(contentResolver, Uri.parse(it)) }, network = true), pdf = PdfBoxAndroid(this), localCode = LocalCode(File(noBackupFilesDir, "python"), HiddenWebView(this)), browses = true, runsWatches = true, catchesUp = true)
    }

    /** Not for debug builds, which are signed with another key and stay a separate app. */
    val updates: Updater? by lazy {
        if (BuildConfig.DEBUG) null
        else Updater(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, "swarm.apk", File(cacheDir, "updates"), CoroutineScope(SupervisorJob() + Dispatchers.Default), eager = false) { file, _ ->
            openInstaller(file)
            // Android closes Swarm itself, if the person goes ahead.
            false
        }
    }

    private fun openInstaller(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            throw ChatException("This device doesn't let apps be installed.", e)
        }
    }

    /** How the server wakes this phone. */
    val pushes by lazy { Pushes(this, MainScope()) }

    /** Whether Swarm is on screen. */
    val front = MutableStateFlow(false)

    override fun onCreate() {
        super.onCreate()
        // Lets the link to other devices look up addresses. Has to come before it starts.
        IrohAndroid.installAndroidContext(this)
        Pushes.init(this)
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = swarm.networkChanged()
        })
        // Copies that were made for other apps to show. Swarm's own are encrypted, so these shouldn't stay around.
        thread { File(cacheDir, "opened").deleteRecursively() }
        MainScope().launch {
            combine(swarm.state, updates?.state ?: flowOf(null)) { it, update -> it.hosting > 0 || it.signingIn > 0 || it.working || update is UpdateState.Downloading }
                .distinctUntilChanged()
                .collect { replying -> ReplyService.set(this@SwarmApplication, replying) }
        }
        MainScope().launch { swarm.wakeAt.collect { WatchJob.next(this@SwarmApplication, it) } }
        MainScope().launch { swarm.news.collect { Notices.show(this@SwarmApplication, it) } }
        pushes.start()
        MainScope().launch { swarm.state.map { it.asking }.distinctUntilChanged().collect { if (it != null) Notices.settle(this@SwarmApplication, it) } }
        // What's on screen needs no notification any more.
        MainScope().launch { combine(swarm.state.map { it.openId }, front) { open, front -> open.takeIf { front } }.distinctUntilChanged().collect { if (it != null) Notices.clear(this@SwarmApplication, it) } }
    }
}
