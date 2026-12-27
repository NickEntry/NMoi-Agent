package com.nmoi.agent.ui

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 应用内日志文件的落盘与轮转。**一个通道一个文件**（`files/logs/{context,request,debug}.log`）。
 *
 * 为什么不在 logcat 里就够了：2026-10-23 真机上整段 `NMoi/` 前缀的日志消失了——
 * `app_log/enabled=true`、`force-stop` 之后是新 pid、`App 启动入口` 是 `onCreate`
 * 的第一句，`logcat -d` 里一条都没有。同一台机器更早出现过的只有 `E NMoi/NMoiIcon`。
 * 也就是说 `I` 级输出被 ROM 吞了。**证据不能只放在别人手里能关掉的那根线上。**
 *
 * 形状：单文件、追写、封顶。超过上限时保留**最新的一半**（不是全清）——
 * 全清会让"刚复现完去翻日志"正好翻到空文件。
 *
 * 线程（D625）：调用方（可能是主线程——滚动、生成、建行都在写日志）只把这一行
 * **放进队列**，真正的 open/trim/write 在一条后台线程上做。以前是同步写盘，
 * 性能日志自己把被测量的那一帧拖长了。队列有上限（512 条），满了丢最旧的并计数；
 * 进程被砍时队列里没写下去的几行会丢——logcat 那份还在，这个代价换的是主线程不碰磁盘。
 */
internal object LogFile {
    private val lock = Any()
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    private class Pending(
        val folder: File,
        val fileName: String,
        val bytes: ByteArray,
        val limitBytes: Long,
    )

    private const val MAX_PENDING = 512
    private val queue = ArrayBlockingQueue<Pending>(MAX_PENDING)
    private val writerStarted = AtomicBoolean(false)
    private val dropped = AtomicLong(0)

    private fun ensureWriter() {
        if (!writerStarted.compareAndSet(false, true)) return
        val thread = Thread({
            while (true) {
                val first = try {
                    queue.take()
                } catch (_: InterruptedException) {
                    continue
                }
                writeOne(first)
                val batch = ArrayList<Pending>()
                queue.drainTo(batch)
                for (item in batch) writeOne(item)
            }
        }, "nmoi-log")
        thread.isDaemon = true
        thread.start()
    }

    private fun writeOne(item: Pending) {
        synchronized(lock) {
            // 写日志失败不能让调用方跟着崩：这条路径在崩溃排查里最常被用到。
            runCatching {
                item.folder.mkdirs()
                val file = File(item.folder, item.fileName)
                if (item.limitBytes > 0 && file.length() + item.bytes.size > item.limitBytes) {
                    trim(file, item.limitBytes / 2)
                }
                FileOutputStream(file, true).use { it.write(item.bytes) }
            }
        }
    }

    fun append(
        dir: File?,
        fileName: String,
        tag: String,
        level: Char,
        message: String,
        limitBytes: Long,
    ) {
        val folder = dir ?: return
        val line = "${LocalTime.now().format(timeFormat)} $level/$tag: $message\n"
        val bytes = line.toByteArray(Charsets.UTF_8)
        ensureWriter()
        if (!queue.offer(Pending(folder, fileName, bytes, limitBytes))) {
            dropped.incrementAndGet()
        }
    }

    /** 等队列写空（读/清文件之前调一下，别读到旧的那一份）。 */
    fun flush(timeoutMs: Long = 300) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!queue.isEmpty() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(5)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    fun size(dir: File?, fileName: String): Long {
        val folder = dir ?: return 0L
        flush()
        return synchronized(lock) {
            runCatching { File(folder, fileName).length() }.getOrDefault(0L)
        }
    }

    /** 末尾最多 [maxBytes] 字节。切在多字节字符中间时，头一行可能是替换字符——不修，代价比丢一行小。 */
    fun tail(dir: File?, fileName: String, maxBytes: Int): String {
        val folder = dir ?: return ""
        flush()
        synchronized(lock) {
            return runCatching {
                val file = File(folder, fileName)
                if (!file.exists() || maxBytes <= 0) return ""
                val size = file.length()
                val start = maxOf(0L, size - maxBytes)
                val buffer = ByteArray((size - start).toInt())
                RandomAccessFile(file, "r").use { handle ->
                    handle.seek(start)
                    handle.readFully(buffer)
                }
                var offset = 0
                // 不是从头开始的话，先跳过被截断的那半行。
                if (start > 0) {
                    while (offset < buffer.size && buffer[offset] != '\n'.code.toByte()) offset++
                    if (offset < buffer.size) offset++
                }
                String(buffer, offset, buffer.size - offset, Charsets.UTF_8)
            }.getOrDefault("")
        }
    }

    fun clear(dir: File?, fileName: String) {
        val folder = dir ?: return
        flush()
        synchronized(lock) {
            runCatching {
                File(folder, fileName).delete()
                File(folder, "$fileName.tmp").delete()
            }
        }
    }

    /**
     * 砍到只剩最新 [keepBytes]。先 `.tmp` 再 rename（D48）：读到半个文件比读不到更坏，
     * 而读它的人正是在排障。
     */
    private fun trim(file: File, keepBytes: Long) {
        val size = file.length()
        if (size <= keepBytes || keepBytes <= 0) return
        val start = size - keepBytes
        val buffer = ByteArray((size - start).toInt())
        RandomAccessFile(file, "r").use { handle ->
            handle.seek(start)
            handle.readFully(buffer)
        }
        var offset = 0
        while (offset < buffer.size && buffer[offset] != '\n'.code.toByte()) offset++
        if (offset < buffer.size) offset++
        val temporary = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(temporary).use { it.write(buffer, offset, buffer.size - offset) }
        if (!temporary.renameTo(file)) {
            file.delete()
            temporary.renameTo(file)
        }
    }
}
