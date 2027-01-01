package com.nmoi.agent.ui

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
 * **放进队列**，真正的 open/trim/write 在一条后台线程上做。队列有上限（512 条），满了丢最旧的并计数；
 * 进程被砍时队列里没写下去的几行会丢——logcat 那份还在，这个代价换的是主线程不碰磁盘。
 *
 * 完成屏障（S11）：读、清、导出不再轮询"队列空没空"，而是往**同一条队列**里放控制消息
 * （`Barrier` / `Clear` / `Snapshot` / `SizeOf`）。后台线程按到达顺序处理，控制消息确认时，
 * 它前面所有日志都已经写完——所以清空之后旧记录不会复活，导出也不会少尾段。
 * 控制消息走 `put`，队列满时等位子，不静默丢。
 */
internal object LogFile {
    private val lock = Any()
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    private sealed class Item

    private class Pending(
        val folder: File,
        val fileName: String,
        val bytes: ByteArray,
        val limitBytes: Long,
    ) : Item()

    private class Barrier(val done: CountDownLatch) : Item()

    private class Clear(val folder: File, val fileName: String, val done: CountDownLatch) : Item()

    private class Snapshot(
        val folder: File,
        val fileName: String,
        val maxBytes: Int,
        val done: CountDownLatch,
        val box: ByteBox,
    ) : Item()

    private class SizeOf(
        val folder: File,
        val fileName: String,
        val done: CountDownLatch,
        val box: LongBox,
    ) : Item()

    private class ByteBox {
        var bytes: ByteArray = ByteArray(0)
    }

    private class LongBox {
        var value: Long = 0L
    }

    private const val MAX_PENDING = 512
    private const val CONTROL_TIMEOUT_MS = 2_000L
    private val queue = ArrayBlockingQueue<Item>(MAX_PENDING)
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
                handle(first)
                val batch = ArrayList<Item>()
                queue.drainTo(batch)
                for (item in batch) handle(item)
            }
        }, "nmoi-log")
        thread.isDaemon = true
        thread.start()
    }

    private fun handle(item: Item) {
        when (item) {
            is Pending -> writeOne(item)
            is Barrier -> item.done.countDown()
            is Clear -> {
                clearNow(item.folder, item.fileName)
                item.done.countDown()
            }
            is Snapshot -> {
                item.box.bytes = readTailBytes(item.folder, item.fileName, item.maxBytes)
                item.done.countDown()
            }
            is SizeOf -> {
                item.box.value = synchronized(lock) {
                    runCatching { File(item.folder, item.fileName).length() }.getOrDefault(0L)
                }
                item.done.countDown()
            }
        }
    }

    /** 控制消息：队列满了就等，不静默丢；被中断也要把 ack 放掉，别让调用方永远等。 */
    private fun enqueue(item: Item) {
        ensureWriter()
        try {
            queue.put(item)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            when (item) {
                is Barrier -> item.done.countDown()
                is Clear -> item.done.countDown()
                is Snapshot -> item.done.countDown()
                is SizeOf -> item.done.countDown()
                else -> Unit
            }
        }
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

    private fun clearNow(folder: File, fileName: String) {
        synchronized(lock) {
            runCatching {
                File(folder, fileName).delete()
                File(folder, "$fileName.tmp").delete()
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

    /** 队列里没写下去的条数（诊断页显示）。 */
    fun droppedCount(): Long = dropped.get()

    /** 等队列写空（读/清文件之前调一下，别读到旧的那一份）。 */
    fun flush(timeoutMs: Long = 300) {
        val done = CountDownLatch(1)
        enqueue(Barrier(done))
        runCatching { done.await(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    fun size(dir: File?, fileName: String): Long {
        val folder = dir ?: return 0L
        val done = CountDownLatch(1)
        val box = LongBox()
        enqueue(SizeOf(folder, fileName, done, box))
        runCatching { done.await(CONTROL_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        return box.value
    }

    /** 末尾最多 [maxBytes] 字节（稳定快照：确认时前面排着的日志都已写完）。 */
    fun snapshotBytes(dir: File?, fileName: String, maxBytes: Int): ByteArray {
        val folder = dir ?: return ByteArray(0)
        val done = CountDownLatch(1)
        val box = ByteBox()
        enqueue(Snapshot(folder, fileName, maxBytes, done, box))
        runCatching { done.await(CONTROL_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        return box.bytes
    }

    /** 末尾最多 [maxBytes] 字节。切在多字节字符中间时，头一行可能是替换字符——不修，代价比丢一行小。 */
    fun tail(dir: File?, fileName: String, maxBytes: Int): String {
        val bytes = snapshotBytes(dir, fileName, maxBytes)
        return if (bytes.isEmpty()) "" else String(bytes, Charsets.UTF_8)
    }

    fun clear(dir: File?, fileName: String) {
        val folder = dir ?: return
        val done = CountDownLatch(1)
        enqueue(Clear(folder, fileName, done))
        runCatching { done.await(CONTROL_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
    }

    private fun readTailBytes(folder: File, fileName: String, maxBytes: Int): ByteArray {
        synchronized(lock) {
            return runCatching {
                val file = File(folder, fileName)
                if (!file.exists() || maxBytes <= 0) {
                    ByteArray(0)
                } else {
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
                    buffer.copyOfRange(offset, buffer.size)
                }
            }.getOrDefault(ByteArray(0))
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
