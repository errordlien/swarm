package app.swarm.android

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import app.swarm.core.ChatStore
import app.swarm.core.FolderPlaces
import app.swarm.core.LocalCode
import app.swarm.core.SwarmController
import computer.iroh.IrohAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import kotlin.concurrent.thread

/** Holds the controller, so a reply outlives the screen. [ReplyService] keeps it going in the background. */
class SwarmApplication : Application() {
    val swarm: SwarmController by lazy {
        SwarmController(ChatStore(filesDir) { KeystoreSecretStore(this, it) }, KeystoreSecretStore(this, "keys.bin"), CoroutineScope(SupervisorJob() + Dispatchers.Default), usualName = Build.MODEL, places = FolderPlaces({ TreeFiles(contentResolver, Uri.parse(it)) }, network = true), pdf = PdfBoxAndroid(this), localCode = LocalCode(File(noBackupFilesDir, "python"), HiddenWebView(this)), runsWatches = true, catchesUp = true)
    }

    /** Whether Swarm is on screen. */
    val front = MutableStateFlow(false)

    override fun onCreate() {
        super.onCreate()
        // Lets the link to other devices look up addresses. Has to come before it starts.
        IrohAndroid.installAndroidContext(this)
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = swarm.networkChanged()
        })
        // Copies that were made for other apps to show. Swarm's own are encrypted, so these shouldn't stay around.
        thread { File(cacheDir, "opened").deleteRecursively() }
        MainScope().launch {
            swarm.state.map { it.hosting > 0 || it.signingIn > 0 || it.working }
                .distinctUntilChanged()
                .collect { replying -> ReplyService.set(this@SwarmApplication, replying) }
        }
        MainScope().launch { swarm.nextWatch.collect { WatchJob.next(this@SwarmApplication, it) } }
        MainScope().launch { swarm.news.collect { Notices.show(this@SwarmApplication, it) } }
        // What's on screen needs no notification any more.
        MainScope().launch { combine(swarm.state.map { it.openId }, front) { open, front -> open.takeIf { front } }.distinctUntilChanged().collect { if (it != null) Notices.clear(this@SwarmApplication, it) } }
    }
}
