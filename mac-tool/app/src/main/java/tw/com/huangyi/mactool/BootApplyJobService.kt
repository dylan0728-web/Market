package tw.com.huangyi.mactool

import android.app.job.JobParameters
import android.app.job.JobService
import android.util.Log
import java.util.Locale

class BootApplyJobService : JobService() {
    @Volatile private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        worker = Thread {
            try {
                val prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
                val mac = prefs.getString(MainActivity.KEY_MAC, null)?.uppercase(Locale.US)
                if (mac == null || !isValidMac(mac)) {
                    jobFinished(params, false)
                    return@Thread
                }
                var applied = false
                repeat(20) {
                    if (Thread.currentThread().isInterrupted) return@Thread
                    val command = "ip link set eth0 down && ip link set dev eth0 address $mac && ip link set eth0 up && ip link show eth0"
                    val result = RootShell.run(command, 15)
                    if (result.exitCode == 0 && result.output.contains(mac, true)) {
                        Log.i(TAG, "Applied saved MAC to eth0: $mac")
                        applied = true
                        return@Thread
                    }
                    Thread.sleep(3000)
                }
                if (!applied) Log.e(TAG, "Could not apply saved MAC to eth0 after retries")
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                Log.e(TAG, "Boot MAC apply failed", e)
            } finally {
                jobFinished(params, false)
            }
        }.also { it.start() }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        worker?.interrupt()
        return true
    }

    private fun isValidMac(value: String): Boolean {
        if (!Regex("(?i)^([0-9A-F]{2}:){5}[0-9A-F]{2}$").matches(value)) return false
        val first = value.substring(0, 2).toInt(16)
        return (first and 1) == 0 && value != "00:00:00:00:00:00"
    }

    companion object { private const val TAG = "HYMacBootJob" }
}