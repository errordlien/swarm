package app.swarm.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Asks the server what's news after something woke this phone, or gives it the answer from a notification. */
class NewsJob : JobService() {
    private val scope = MainScope()
    private val going = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val swarm = (application as SwarmApplication).swarm
        going[params.jobId] = scope.launch {
            val news = params.extras.getLong(NEWS)
            if (news != 0L) swarm.settle(news, params.extras.getBoolean(YES))?.let { Notices.say(applicationContext, "Your answer didn't count", it) }
            else if (!fetch(application as SwarmApplication)) Notices.say(applicationContext, "Swarm has something for you", "Your server couldn't be reached to see what it is. Open Swarm to look.")
            jobFinished(params, false)
        }
        return true
    }

    /** Out of time. Android starts it again when it can. */
    override fun onStopJob(params: JobParameters): Boolean {
        going.remove(params.jobId)?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val FETCH = 3
        private const val NEWS = "news"
        private const val YES = "yes"

        /** False if the server stays out of reach. */
        suspend fun fetch(app: SwarmApplication, tries: Int = 3): Boolean {
            repeat(tries) { n ->
                if (n > 0) delay(3_000L * n)
                // What it finds is shown from the main thread, before Android may freeze Swarm again.
                if (app.swarm.fetchNews()) { delay(500); return true }
            }
            return false
        }

        fun fetch(context: Context) = start(context, FETCH, PersistableBundle())

        // One of each, as several can be answered in a row.
        fun answer(context: Context, news: Long, yes: Boolean) = start(context, 1_000 + (news % 1_000_000_000).toInt(), PersistableBundle().apply { putLong(NEWS, news); putBoolean(YES, yes) })

        private fun start(context: Context, id: Int, what: PersistableBundle) {
            val jobs = context.getSystemService(JobScheduler::class.java)
            fun job() = JobInfo.Builder(id, ComponentName(context, NewsJob::class.java)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setExtras(what)
            // Android only lets so many start at once. The others come a little later.
            val quick = Build.VERSION.SDK_INT >= 31 && runCatching { jobs.schedule(job().setExpedited(true).build()) }.getOrNull() == JobScheduler.RESULT_SUCCESS
            if (!quick) runCatching { jobs.schedule(job().setOverrideDeadline(0).build()) }.onFailure { Log.w("Swarm", "No job for news", it) }
        }
    }
}
