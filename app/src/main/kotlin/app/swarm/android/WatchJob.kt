package app.swarm.android

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Wakes Swarm for watches while it's closed. An alarm gets through while the phone
 * lies still, and asks for a job that may start at once. An ordinary job at the same
 * time is there for when that's refused, and for after the phone restarts.
 */
class WatchJob : JobService() {
    private val scope: CoroutineScope = MainScope()
    private val going = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        running++
        val swarm = (application as SwarmApplication).swarm
        going[params.jobId] = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var done = false
            try {
                swarm.runDue()
                // Swarm may have been started for this and be done before it said.
                wanted = swarm.nextWatch.first()
                done = true
            } finally {
                running--
                // Android stops a job that's scheduled again while it runs, so that waited.
                // One that was cut short has to be picked up again, and until then it isn't due.
                if (running == 0) plan(applicationContext, if (done) wanted else System.currentTimeMillis())
            }
            // After planning the next: once this is said, Android may freeze Swarm.
            jobFinished(params, false)
        }
        return true
    }

    /** Out of time, or the network went. A reply that was cut off is tried again if that does no harm. */
    override fun onStopJob(params: JobParameters): Boolean {
        going.remove(params.jobId)?.cancel()
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ORDINARY = 1
        private const val AT_ONCE = 2

        // Only touched on the main thread.
        private var running = 0
        private var wanted: Long? = null

        /** Sees to it that Swarm is awake [at] that time, or not at all. */
        fun next(context: Context, at: Long?) {
            wanted = at
            if (running == 0) plan(context, at)
        }

        private fun plan(context: Context, at: Long?) {
            val jobs = context.getSystemService(JobScheduler::class.java)
            val alarms = context.getSystemService(AlarmManager::class.java)
            val alarm = PendingIntent.getBroadcast(context, 0, Intent(context, WatchAlarm::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            if (at == null) {
                jobs.cancel(ORDINARY)
                alarms.cancel(alarm)
                return
            }
            // One that's overdue waits for something, like tomorrow's tokens. Swarm looks again now and then.
            val time = System.currentTimeMillis().let { if (at > it) at else it + SOON }
            runCatching { jobs.schedule(job(context, ORDINARY).setMinimumLatency(maxOf(0, time - System.currentTimeMillis())).setPersisted(true).build()) }.onFailure { Log.w("Swarm", "No job for watches", it) }
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, alarm)
        }

        /** Starts straight away, where Android allows it. */
        fun now(context: Context) {
            if (Build.VERSION.SDK_INT < 31 || running > 0) return
            runCatching { context.getSystemService(JobScheduler::class.java).schedule(job(context, AT_ONCE).setExpedited(true).build()) }.onFailure { Log.w("Swarm", "No quick job for watches", it) }
        }

        private fun job(context: Context, id: Int) = JobInfo.Builder(id, ComponentName(context, WatchJob::class.java)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)

        private const val SOON = 15 * 60_000L
    }
}

/** The alarm for the next watch. */
class WatchAlarm : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = WatchJob.now(context)
}
