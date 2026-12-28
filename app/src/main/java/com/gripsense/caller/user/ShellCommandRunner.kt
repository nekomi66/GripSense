package com.gripsense.caller.user

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * UID 2000（Shell）进程内命令执行器。
 * 读取输出放到独立线程，主调用线程带超时 waitFor，避免管道缓冲满或命令卡死导致 UserService 挂起。
 */
object ShellCommandRunner {

    fun run(command: String, timeoutMs: Long = 2000L): String {
        var process: Process? = null
        return try {
            process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()

            val output = StringBuilder()
            val readerThread = Thread({
                try {
                    BufferedReader(InputStreamReader(process.inputStream)).use { br ->
                        val lineBuf = CharArray(4096)
                        while (true) {
                            val n = br.read(lineBuf)
                            if (n < 0) break
                            synchronized(output) {
                                if (output.length < 256_000) output.append(lineBuf, 0, n)
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }, "grip-shell-reader").apply {
                isDaemon = true
            }
            readerThread.start()

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return "ERR: command timeout (${timeoutMs}ms)"
            }
            readerThread.join(300L)
            synchronized(output) { output.toString() }
        } catch (t: Throwable) {
            "ERR: ${t.javaClass.simpleName}: ${t.message}"
        } finally {
            try {
                process?.destroy()
            } catch (_: Throwable) {
            }
        }
    }
}
