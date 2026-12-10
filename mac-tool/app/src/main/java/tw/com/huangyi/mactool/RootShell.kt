package tw.com.huangyi.mactool

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class ShellResult(val exitCode: Int, val output: String)

object RootShell {
    fun run(command: String, timeoutSeconds: Long = 20): ShellResult {
        return try {
            val process = ProcessBuilder("su", "0", "sh", "-c", command).redirectErrorStream(true).start()
            val output = StringBuilder()
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val readerThread = Thread {
                try { reader.forEachLine { output.append(it).append('\n') } } catch (_: Exception) { }
            }
            readerThread.start()
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return ShellResult(124, output.toString() + "\n命令逾時")
            }
            readerThread.join(1000)
            ShellResult(process.exitValue(), output.toString().trim())
        } catch (e: Exception) {
            ShellResult(1, e.message ?: e.javaClass.simpleName)
        }
    }
}