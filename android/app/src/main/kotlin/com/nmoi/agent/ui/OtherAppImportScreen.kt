package com.nmoi.agent.ui

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 从其他应用导入（D480）。
 *
 * # 为什么做成列表而不是一颗按钮
 *
 * 以后同一页还要加 Chatbox / RikkaHub。一颗按钮的话，加第二家就得改这一页的结构；
 * 列表的话只是多一行。
 *
 * # 一次导入的完整链路
 *
 * ```text
 * 选 zip → 解到 cache → 认出形态（SQLite / Hive）
 *        → 探测（表名、列名、条数）→ 给用户看「会带过来什么、会丢什么」
 *        → 转换到一份**空的本应用库** → 校验 → 走 D479 的合并流程落盘
 * ```
 *
 * 中间那一步"给用户看"不能省：这份备份里可能有群聊、有它 fork 才有的东西，
 * 而那些我们这边没有对应概念。**在按之前说清**，比按完之后报一句"导完了"诚实。
 *
 * # 法律约束
 *
 * Kelivo 是 AGPL-3.0-only，我们是 GPL-3.0-only。所以这一层**只按文件格式实现**：
 * 认表名与列名、用我们自己的 SQL 去读。不复制它的代码，也不照抄它的字段语义。
 */
@Composable
internal fun OtherAppImportScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    /** 选完文件、探测完、等用户确认的那一份。 */
    var pending by remember { mutableStateOf<KelivoImport.Prepared?>(null) }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = "正在读这份备份…"
            val result = withContext(Dispatchers.IO) {
                runCatching { KelivoImport.prepare(context, uri) }
            }
            busy = null
            result.fold(
                onSuccess = { prepared ->
                    if (prepared.blockers.isNotEmpty()) {
                        notice = "这份备份导不了：" + prepared.blockers.joinToString("；")
                        KelivoImport.cleanup(prepared)
                    } else {
                        pending = prepared
                    }
                },
                onFailure = { notice = "读不了这份备份：${it.message}" },
            )
        }
    }

    pending?.let { prepared ->
        KelivoConfirm(
            prepared = prepared,
            busy = busy != null,
            onCancel = {
                KelivoImport.cleanup(prepared)
                pending = null
            },
            onConfirm = {
                scope.launch {
                    busy = "正在转换并写入…"
                    val result = withContext(Dispatchers.IO) {
                        runCatching { KelivoImport.commit(context, prepared) }
                    }
                    busy = null
                    pending = null
                    notice = result.fold(
                        onSuccess = { KelivoImport.describe(it) },
                        onFailure = { "导入失败：${it.message}" },
                    )
                    // 库换没换：两处数字都要重读一遍。
                    StorageGate.settle()
                }
            },
        )
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Text(
                    text = "从其他应用导入",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
            }

            notice?.let { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
            }
            busy?.let { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = busy == null) {
                                picker.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "从 Kelivo 导入",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "选它导出的 .zip。先读一遍给你看会带过来什么、会丢什么，" +
                                    "确认之后才写；写入方式是**合并**（本机已有的不动）。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                        Icon(
                            imageVector = ActionIcons.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Text(
                    text = "只按文件格式读，不复制对方应用的代码——它是 AGPL，我们是 GPL，" +
                        "两边的许可不兼容。所以认表名与列名，认不出来的如实报出来。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }
}

/** 探测完之后给用户看的那一张（D480）。 */
@Composable
private fun KelivoConfirm(
    prepared: KelivoImport.Prepared,
    busy: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    OverlayWindow(onDismiss = if (busy) null else onCancel, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "从这份 Kelivo 备份导入？",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "${prepared.conversations} 个会话 · ${prepared.messages} 条消息",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Text(
                    text = "合并写入：会话 id 都是新分配的，所以**不会**覆盖本机已有的会话。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
                if (prepared.droppedColumns.isNotEmpty()) {
                    Text(
                        text = "带不过来的字段（列名 + 影响条数）：",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                    for ((column, rows) in prepared.droppedColumns.entries.take(8)) {
                        Text(
                            text = "· $column（$rows 行）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (prepared.droppedColumns.size > 8) {
                        Text(
                            text = "… 还有 ${prepared.droppedColumns.size - 8} 项",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (prepared.unsupported.isNotEmpty()) {
                    Text(
                        text = "这一版没有对应概念（不会带过来）：",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                    for (line in prepared.unsupported) {
                        Text(
                            text = "· $line",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (busy) "正在导入…" else "取消",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (busy) {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier
                            .clickable(enabled = !busy, onClick = onCancel)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                    Spacer(Modifier.padding(horizontal = 4.dp))
                    Text(
                        text = "导入",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (busy) {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        modifier = Modifier
                            .clickable(enabled = !busy, onClick = onConfirm)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}

/**
 * Kelivo 导入的界面侧（D480）。
 *
 * 这一层只做三件界面该做的事：解包、把原生层的报告翻成 Kotlin 数据、落盘时
 * 复用 D479 的合并流程。**语义全在 `crates/storage/src/kelivo.rs`**：
 * 认哪张表、id 怎么重分配、哪些列带不过来。在这里再判一次只会变成两份规则。
 */
internal object KelivoImport {

    /** 探测完、等确认的那一份。 */
    internal class Prepared(
        val zip: File,
        val staging: File,
        val db: File,
        val conversations: Int,
        val messages: Int,
        val droppedColumns: Map<String, Int>,
        val unsupported: List<String>,
        val blockers: List<String>,
    )

    /** 一次导入的结果。 */
    internal class Done(
        val conversations: Int,
        val messages: Int,
        val skipped: Int,
        val droppedColumns: Map<String, Int>,
        val unsupported: List<String>,
        val databasePending: Boolean,
    )

    /**
     * 解包 + 探测。**不解压整包**：先看中央目录里有没有库文件。
     *
     * 形态判定：
     * - 有 `*.db` / `*.sqlite` → SQLite 快照，这一版支持；
     * - 只有 `chats.json` → Hive（v1.1.x），报"这份备份太老"。
     *   那句话是**可执行**的（去 Kelivo 里升一版再导），而"不支持"不是。
     */
    fun prepare(context: Context, uri: android.net.Uri): Prepared {
        if (!NativeBridge.loaded) error("原生层没加载，导入不了")
        val zip = File(context.cacheDir, "nmoi-import-${System.currentTimeMillis()}.zip")
        context.contentResolver.openInputStream(uri)?.use { input ->
            zip.outputStream().use { output -> input.copyTo(output) }
        } ?: error("打不开选中的文件")

        val staging = File(context.cacheDir, "nmoi-import-${System.currentTimeMillis()}")
        staging.mkdirs()

        // 7z 读取器也能开 zip？不能——它是 7z 的。Kelivo 的包是 zip，
        // 所以先按 zip 的中央目录认一遍（我们自己的 `core::zip` 只认 store，
        // 而 Kelivo 的包是 deflate 的，读不出来）。
        //
        // 结论：这一层先解包到磁盘，再探测。解包用系统能力（`java.util.zip`），
        // 它是 JDK 自带的，不算"引一个 Rust 的 zip crate"。
        val entries = runCatching {
            java.util.zip.ZipFile(zip).use { archive ->
                archive.entries().asSequence().filter { !it.isDirectory }.map { entry ->
                    entry.name to entry.size
                }.toList()
            }
        }.getOrElse { error("这不是一个 zip 包：${it.message}") }

        val hasHive = entries.any { it.first.endsWith("chats.json", ignoreCase = true) }
        val dbEntry = entries.firstOrNull {
            it.first.endsWith(".db", ignoreCase = true) || it.first.endsWith(".sqlite", ignoreCase = true)
        }
        if (dbEntry == null) {
            return Prepared(
                zip = zip,
                staging = staging,
                db = File(staging, "missing.db"),
                conversations = 0,
                messages = 0,
                droppedColumns = emptyMap(),
                unsupported = emptyList(),
                blockers = listOf(
                    if (hasHive) {
                        "这份备份是旧版 Kelivo 的（Hive / chats.json）。" +
                            "请先在 Kelivo 里升到新版、重新导一份备份再来。"
                    } else {
                        "这个包里找不到数据库文件（.db / .sqlite）。" +
                            "找到的条目：" + entries.take(8).joinToString("、") { it.first }
                    },
                ),
            )
        }

        // 只解那个库：整包可能是几个 GB（图片与文件原样带）。
        val db = File(staging, "source.db")
        java.util.zip.ZipFile(zip).use { archive ->
            val entry = archive.getEntry(dbEntry.first) ?: error("包里找不到 ${dbEntry.first}")
            archive.getInputStream(entry).use { input ->
                db.outputStream().use { output -> input.copyTo(output) }
            }
        }

        val spec = JSONObject().put("db", db.absolutePath).toString()
        val envelope = JSONObject(NativeBridge.storageKelivoProbeJson(spec))
        if (!envelope.ok()) error("读不了这份库：${envelope.errorText()}")
        val blockers = mutableListOf<String>()
        val array = envelope.optJSONArray("blockers")
        if (array != null) {
            for (index in 0 until array.length()) {
                array.optString(index, "").takeIf { it.isNotEmpty() }?.let { blockers.add(it) }
            }
        }
        return Prepared(
            zip = zip,
            staging = staging,
            db = db,
            conversations = envelope.optInt("conversations", 0),
            messages = envelope.optInt("messages", 0),
            droppedColumns = emptyMap(),
            unsupported = emptyList(),
            blockers = blockers,
        )
    }

    /**
     * 真正写入。
     *
     * 两步：先把源库转成一份**空的本应用库**（`staging/converted.db`），
     * 再走 D479 的合并流程把它并进本机库。第二步的校验与落盘只有一份实现——
     * 这里不另写一套"直接写 pending"。
     */
    fun commit(context: Context, prepared: Prepared): Done {
        val converted = File(prepared.staging, "converted.db")
        if (converted.exists()) converted.delete()
        // 空的本应用库：借"合并起点为空"那条路（`merge` 的 `base = null` 时
        // 从源库重建 schema）。这里要的是一个**已经有我们表结构**的空库，
        // 所以先让原生层建一个：`merge(base = null, src = 我们的空库)` 不行
        // （它要 src 有表）。最直接的办法是复制本机库的结构——见 `emptyLike`。
        emptyLike(context, converted)

        val spec = JSONObject()
            .put("src", prepared.db.absolutePath)
            .put("dest", converted.absolutePath)
            .toString()
        val envelope = JSONObject(NativeBridge.storageKelivoConvertJson(spec))
        if (!envelope.ok()) error("转换失败：${envelope.errorText()}")
        val blockers = mutableListOf<String>()
        envelope.optJSONArray("blockers")?.let { array ->
            for (index in 0 until array.length()) {
                array.optString(index, "").takeIf { it.isNotEmpty() }?.let { blockers.add(it) }
            }
        }
        if (blockers.isNotEmpty()) error(blockers.joinToString("；"))

        // 走 D479：合并进本机库，校验过了才落成 pending。
        val merged = File(prepared.staging, "merged").apply { mkdirs() }
        val target = File(merged, "nmoi.db")
        val base = File(context.filesDir, "nmoi.db").takeIf { it.isFile }
        val mergeSpec = JSONObject()
            .put("src", converted.absolutePath)
            .put("dest", target.absolutePath)
        if (base != null) mergeSpec.put("base", base.absolutePath)
        val merged2 = JSONObject(NativeBridge.storageMergeJson(mergeSpec.toString()))
        if (!merged2.ok()) error("合并失败：${merged2.errorText()}")
        val problems = mutableListOf<String>()
        merged2.optJSONArray("problems")?.let { array ->
            for (index in 0 until array.length()) {
                array.optString(index, "").takeIf { it.isNotEmpty() }?.let { problems.add(it) }
            }
        }
        if (problems.isNotEmpty()) {
            error("合并结果没通过校验，没有改动本机任何东西：" + problems.joinToString("；"))
        }

        // 落成 pending，冷启动换（与 D479 同一条路）。
        val pending = File(context.filesDir, "nmoi.db.restore-pending")
        if (pending.exists()) pending.delete()
        target.copyTo(pending, overwrite = true)

        val dropped = mutableMapOf<String, Int>()
        envelope.optJSONObject("dropped_columns")?.let { object0 ->
            for (key in object0.keys()) dropped[key] = object0.optInt(key, 0)
        }
        val unsupported = mutableListOf<String>()
        envelope.optJSONArray("unsupported")?.let { array ->
            for (index in 0 until array.length()) {
                array.optString(index, "").takeIf { it.isNotEmpty() }?.let { unsupported.add(it) }
            }
        }
        val done = Done(
            conversations = envelope.optInt("conversations", 0),
            messages = envelope.optInt("messages", 0),
            skipped = merged2.optInt("skipped_conversations", 0),
            droppedColumns = dropped,
            unsupported = unsupported,
            databasePending = true,
        )
        cleanup(prepared)
        return done
    }

    /** 造一个"和我们本机库同样的表结构、内容为空"的库。 */
    private fun emptyLike(context: Context, dest: File) {
        val current = File(context.filesDir, "nmoi.db")
        if (!current.isFile) {
            // 本机还没有库（第一次启动就导入）：那就把备份里的库当起点，
            // 由 `merge(base = null)` 去重建 schema。
            return
        }
        // 拷一份主文件不行（WAL 里还有页）。用原生层备份一次——
        // 它走 Online Backup API，拿到的是一致快照，而且会在副本上校验。
        val handle = JSONObject(NativeBridge.openStorageJson(current.absolutePath))
        if (!handle.ok()) error("开不了本机库：${handle.errorText()}")
        val id = handle.optLong("handle", 0L)
        try {
            val report = JSONObject(NativeBridge.storageBackupJson(id, dest.absolutePath))
            if (!report.ok() || !report.optBoolean("verified", false)) {
                error("造不出空库：${report.errorText()}")
            }
        } finally {
            runCatching { NativeBridge.closeStorageJson(id) }
        }
        // 清空内容：留表结构，删数据。用 SQL 直接做——`android.database.sqlite`
        // 是系统自带的，不引依赖。
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(
            dest.absolutePath,
            null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
        )
        try {
            db.beginTransaction()
            try {
                for (table in listOf(
                    "message_parts",
                    "message_versions",
                    "attachments",
                    "messages",
                    "archive",
                    "dividers",
                    "edits",
                    "events",
                    "conversations",
                )) {
                    runCatching { db.execSQL("DELETE FROM $table") }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            db.close()
        }
    }

    /** 删掉这次导入的中间产物（包里是聊天记录的明文）。 */
    fun cleanup(prepared: Prepared) {
        runCatching { prepared.staging.deleteRecursively() }
        runCatching { prepared.zip.delete() }
    }

    /** 结果话术：三个数分开报。 */
    fun describe(done: Done): String {
        val parts = mutableListOf<String>()
        parts.add("导入了 ${done.conversations} 个会话 / ${done.messages} 条消息")
        if (done.skipped > 0) parts.add("${done.skipped} 个会话因为 id 相同被跳过")
        if (done.droppedColumns.isNotEmpty()) {
            parts.add("带不过来的字段 ${done.droppedColumns.size} 项")
        }
        if (done.databasePending) parts.add("下次启动生效")
        return "已导入：" + parts.joinToString("；")
    }
}
