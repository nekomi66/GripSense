package com.gripsense.caller.user

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * UID 2000（Shell）进程内命令执行器。
 * 读取输出放到独立守护线程池，主调用线程带超时 waitFor，避免管道缓冲满、句柄泄漏或命令卡死导致 UserService 挂起。
 */
object ShellCommandRunner {

    data class Result(val exitCode: Int, val output: String)

    private val readerPool = ThreadPoolExecutor(
        4,
        12,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(64)
    ) { r ->
        Thread(r, "grip-shell-reader").apply { isDaemon = true }
    }.apply {
        allowCoreThreadTimeOut(true)
    }

    fun run(command: String, timeoutMs: Long = 2000L): String =
        runWithExitCode(command, timeoutMs).output

    fun runWithExitCode(command: String, timeoutMs: Long = 2000L): Result =
        runArgs(listOf("sh", "-c", command), timeoutMs)

    fun runArgs(args: List<String>, timeoutMs: Long = 2000L): Result {
        if (args.isEmpty()) return Result(-1, "ERR: empty command")
        var process: Process? = null
        var readerFuture: Future<*>? = null
        return try {
            val proc = ProcessBuilder(args)
                .redirectErrorStream(true)
                .start()
            process = proc

            val output = StringBuilder()
            readerFuture = readerPool.submit {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                        val lineBuf = CharArray(4096)
                        while (!Thread.currentThread().isInterrupted) {
                            val n = br.read(lineBuf)
                            if (n < 0) break
                            synchronized(output) {
                                if (output.length < 256_000) output.append(lineBuf, 0, n)
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }

            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                try {
                    proc.inputStream.close()
                } catch (_: Throwable) {
                }
                readerFuture.cancel(true)
                return Result(-1, "ERR: command timeout (${timeoutMs}ms)")
            }
            try {
                readerFuture.get(300L, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
                readerFuture.cancel(true)
            }
            val code = try {
                proc.exitValue()
            } catch (_: Throwable) {
                -1
            }
            Result(code, synchronized(output) { output.toString() })
        } catch (t: Throwable) {
            readerFuture?.cancel(true)
            Result(-1, "ERR: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            try {
                process?.outputStream?.close()
            } catch (_: Throwable) {
            }
            try {
                process?.inputStream?.close()
            } catch (_: Throwable) {
            }
            try {
                process?.errorStream?.close()
            } catch (_: Throwable) {
            }
            try {
                process?.destroy()
            } catch (_: Throwable) {
            }
        }
    }
}
