package tw.com.huangyi.mactool

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        try {
            val component = ComponentName(context, BootApplyJobService::class.java)
            val job = JobInfo.Builder(JOB_ID, component)
                .setMinimumLatency(1000)
                .setOverrideDeadline(15000)
                .build()
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val result = scheduler.schedule(job)
            Log.i(TAG, "Scheduled boot MAC apply job: $result")
        } catch (e: Exception) {
            Log.e(TAG, "Could not schedule boot MAC apply job", e)
        }
    }
    companion object {
        const val JOB_ID = 772811
        private const val TAG = "HYMacBoot"
    }
}