package com.hongguo.watch.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log
import com.hongguo.watch.HongguoWatchApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 原生 `JobScheduler` 周期检测服务（API 24+ 零三方依赖，省电不拖慢冷启动）。
 *
 * 联网条件下由系统按节能窗口每约 2 小时触发一次，检查用户预约的新剧是否已上线；
 * 发现新上线剧集立即发出手表通知。
 */
class ReservationCheckJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val jobParams = params ?: return false
        val app = application as? HongguoWatchApp ?: return false
        activeJob?.cancel()
        activeJob = serviceScope.launch {
            try {
                if (!app.container.settings.reservationNotifyEnabledNow()) {
                    cancel(applicationContext)
                    return@launch
                }
                app.container.reservationMonitor.checkNow(force = true)
            } catch (err: Exception) {
                Log.w(TAG, "background check failed: ${err.message}")
            } finally {
                jobFinished(jobParams, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        activeJob?.cancel()
        activeJob = null
        return false
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ReservationJob"
        const val JOB_ID = 7401
        const val CHECK_INTERVAL_MS = 4L * 60L * 60L * 1000L

        fun schedule(context: Context) {
            val appCtx = context.applicationContext
            val scheduler = appCtx.getSystemService(JobScheduler::class.java) ?: return
            val interval = maxOf(CHECK_INTERVAL_MS, JobInfo.getMinPeriodMillis())
            val existing = scheduler.getPendingJob(JOB_ID)
            if (existing != null && existing.intervalMillis == interval) return
            val component = ComponentName(appCtx, ReservationCheckJobService::class.java)
            val result = trySchedule(scheduler, component, interval, persisted = true)
            if (result != JobScheduler.RESULT_SUCCESS) {
                trySchedule(scheduler, component, interval, persisted = false)
            }
        }

        fun cancel(context: Context) {
            val scheduler = context.applicationContext.getSystemService(JobScheduler::class.java) ?: return
            runCatching { scheduler.cancel(JOB_ID) }
        }

        private fun trySchedule(
            scheduler: JobScheduler,
            component: ComponentName,
            intervalMs: Long,
            persisted: Boolean,
        ): Int = runCatching {
            val builder = JobInfo.Builder(JOB_ID, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(intervalMs)
                .setPersisted(persisted)
            if (Build.VERSION.SDK_INT >= 26) {
                builder.setRequiresBatteryNotLow(true)
            }
            scheduler.schedule(builder.build())
        }.getOrDefault(JobScheduler.RESULT_FAILURE)
    }
}
