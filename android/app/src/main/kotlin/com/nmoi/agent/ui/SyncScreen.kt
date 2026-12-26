package com.nmoi.agent.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 同步（D617）：设置 → 应用设置 →「同步」。
 *
 * 这一页只做四件事：填共享目录、开关、立即同步、看结果。
 * 语义跟 `notes/sync-design.md` 对齐：
 *
 * - **一条会话同一时间只有一个写者**（owner = 建它的那台设备）。别的设备的会话在这边是只读的，
 *   要接着写就接管（接管入口还没做，下一轮）。
 * - 共享目录里每台设备一条日志（`nmoi-sync/devices/<device>.jsonl`），一行一个 op。
 * - 「立即同步」= 读别人的日志（pull）+ 把还没导过的会话导出去（export）。
 */
internal object SyncSettings {
    private const val PREFS = "nmoi_sync"
    private const val KEY_DIR = "dir"
    private const val KEY_ON = "on"

    fun dir(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DIR, "") ?: ""

    fun on(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, false)

    fun save(context: Context, dir: String, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_DIR, dir)
            .putBoolean(KEY_ON, on)
            .apply()
    }
}

/** 设置 → 应用设置 → 同步。 */
@Composable
internal fun SyncScreen(databasePath: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dir by remember { mutableStateOf(SyncSettings.dir(context)) }
    var on by remember { mutableStateOf(SyncSettings.on(context)) }
    var status by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }

    // 进这一页先把存着的配置推给原生层（进程重启之后原生层是空的），再读一次状态。
    LaunchedEffect(Unit) {
        val saved = SyncSettings.dir(context)
        val savedOn = SyncSettings.on(context)
        val text = withContext(Dispatchers.IO) {
            runCatching {
                withStorage(databasePath) { handle ->
                    NmoiFfi.syncSet(
                        handle,
                        JSONObject().put("dir", saved.takeIf { it.isNotBlank() }).put("on", savedOn),
                    ).getOrThrow()
                    NmoiFfi.syncStatus(handle).getOrThrow()
                }
            }.getOrNull()
        }
        status = text?.let { describe(it) }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Text(
                    text = "同步",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
            }

            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                SettingsCard(modifier = Modifier.padding(top = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("启动同步", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "打开之后：本地写进共享目录的日志；别的设备建的会话在这边只读",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = on,
                            onCheckedChange = { next ->
                                on = next
                                scope.launch { push(databasePath, context, dir, next) { status = it } }
                            },
                        )
                    }
                }

                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text("共享目录", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "两台设备都看得到的目录（网盘同步目录 / 局域网共享）。里面会有一个 nmoi-sync/",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        SettingField(
                            value = dir,
                            onChange = { dir = it },
                            placeholder = "/storage/emulated/0/Download/nmoi-sync",
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        )
                    }
                }

                Row(modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
                    SettingChip("保存并应用", selected = true) {
                        scope.launch {
                            SyncSettings.save(context, dir, on)
                            push(databasePath, context, dir, on) { status = it }
                            notice = "已保存：${if (on) "同步开着" else "同步关着（只记设置）"}"
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    SettingChip("立即同步", selected = false) {
                        if (dir.isBlank()) {
                            notice = "先填共享目录"
                            return@SettingChip
                        }
                        busy = "正在同步…"
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching {
                                    withStorage(databasePath) { handle ->
                                        val pulled = NmoiFfi.syncPull(handle, dir.trim()).getOrThrow()
                                        val exported = NmoiFfi.syncExport(handle, dir.trim()).getOrThrow()
                                        "读进 ${pulled.optInt("applied")} 条 · 跳过 ${pulled.optInt("skipped")} 条" +
                                            " · 导出 ${exported.optInt("exported")} 条会话"
                                    }
                                }
                            }
                            busy = null
                            result.fold(
                                onSuccess = { notice = it },
                                onFailure = { notice = "同步失败：${it.message}" },
                            )
                        }
                    }
                }

                Row(modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)) {
                    SettingChip("清理同步缓存", selected = false) {
                        if (dir.isBlank()) {
                            notice = "先填共享目录"
                            return@SettingChip
                        }
                        busy = "正在清理…"
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching {
                                    withStorage(databasePath) { handle ->
                                        NmoiFfi.syncSweep(handle, dir.trim()).getOrThrow()
                                    }
                                }
                            }
                            busy = null
                            result.fold(
                                onSuccess = { swept ->
                                    val kb = ((swept?.optLong("bytes") ?: 0L) + 512) / 1024
                                    notice = "清掉 ${swept?.optInt("removed") ?: 0} 个没人引用的缓存（$kb KB）" +
                                        " · 留着 ${swept?.optInt("kept") ?: 0} 个"
                                },
                                onFailure = { notice = "清理失败：${it.message}" },
                            )
                        }
                    }
                }

                busy?.let { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                    )
                }

                status?.let { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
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
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/** 把这一页的配置推给原生层，回来把状态写成一行。 */
private suspend fun push(
    databasePath: String,
    context: Context,
    dir: String,
    on: Boolean,
    report: (String) -> Unit,
) {
    SyncSettings.save(context, dir, on)
    val text = withContext(Dispatchers.IO) {
        runCatching {
            withStorage(databasePath) { handle ->
                NmoiFfi.syncSet(
                    handle,
                    JSONObject().put("dir", dir.trim().takeIf { it.isNotBlank() }).put("on", on),
                ).getOrThrow()
                NmoiFfi.syncStatus(handle).getOrThrow()
            }
        }.getOrNull()
    }
    report(text?.let { describe(it) } ?: "推给原生层失败（看 设置 → 调试 → 日志）")
}

private fun describe(status: JSONObject): String {
    val on = status.optBoolean("on", false)
    val exported = status.optInt("exported", 0)
    val total = status.optInt("conversations", 0)
    val device = status.optString("device", "")
    return if (on) {
        "同步开着 · 已导出 $exported / $total 条会话 · 本机 $device"
    } else {
        "同步关着 · 已导出 $exported / $total 条会话 · 本机 $device"
    }
}

/** 开一个存储句柄、干完就还回去。页面不该长期占着句柄。 */
private suspend fun <T> withStorage(databasePath: String, body: suspend (Long) -> T): T? {
    val opened = runCatching { StorageGate.open(databasePath) }.getOrNull() ?: return null
    if (!opened.ok()) return null
    val handle = opened.optLong("handle", 0L)
    if (handle == 0L) return null
    return try {
        body(handle)
    } finally {
        runCatching { NativeBridge.closeStorageJson(handle) }
    }
}
