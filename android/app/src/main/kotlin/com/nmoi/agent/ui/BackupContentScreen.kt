package com.nmoi.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/**
 * 备份与导入内容（D464）。用户 2026-11-29 的截图与要求：
 *
 * > 「类型分开，弄成可选……可以进这个选择里面选完然后点确认，就会变更，
 * >   如果返回不确认就不会变更这个选择，这个选择会影响导入和导出」
 *
 * # 取消语义是这一页的重点
 *
 * 进来时从磁盘读一份，改动只存在 `draft` 里。**点「保存」才写盘，按返回或取消就丢掉**。
 * 不这么做的话，用户拨了三个开关又想反悔，就没有退路了——而这一页的开关决定
 * "下次备份带走什么"，那是要能反悔的。
 *
 * 所以：返回键 = 取消。页头右上角只有一颗「保存」。
 *
 * # 工作区那一项点进去是二级页
 *
 * 用户要的：「点击右侧开关是开启和关闭，但是点击这一项本身会进入选择页面，
 * 可以选择某些工作区作为黑名单」。所以那一行的行体与开关是两个热区。
 */
@Composable
internal fun BackupContentScreen(
    context: android.content.Context,
    onBack: () -> Unit,
) {
    // 进来那一刻的快照：之后所有改动都在 draft 上，取消就还原。
    val original = remember { BackupContent.load(context) }
    var draft by remember { mutableStateOf(original) }
    var drilling by remember { mutableStateOf(false) }

    val dirty = draft != original

    fun finish() {
        if (dirty) BackupContent.save(context, draft)
        onBack()
    }

    if (drilling) {
        WorkspaceExcludeScreen(
            context = context,
            excluded = draft.workspaceExclude,
            onApply = { next ->
                draft = draft.copy(workspaceExclude = next)
                drilling = false
            },
            onBack = { drilling = false },
        )
        return
    }

    // 返回 = 取消。不写盘。
    BackHandler(enabled = true) { onBack() }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Text(
                    text = "备份与导入内容",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
                Text(
                    text = "保存",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (dirty) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                    },
                    modifier = Modifier
                        .clickable(enabled = dirty) { finish() }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = "${draft.summary()} 项会进备份，也决定导入时收哪几项。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 10.dp),
                )

                SettingsCard {
                    for ((index, kind) in BackupContent.Kind.entries.withIndex()) {
                        if (index > 0) RowDivider(leading = 52.dp)
                        ContentRow(
                            kind = kind,
                            on = draft.has(kind),
                            excludedCount = if (kind == BackupContent.Kind.Workspace) {
                                draft.workspaceExclude.size
                            } else {
                                0
                            },
                            onToggle = { next ->
                                draft = if (next) {
                                    draft.copy(on = draft.on + kind)
                                } else {
                                    draft.copy(on = draft.on - kind)
                                }
                            },
                            onDrill = if (kind.drillable) {
                                { drilling = true }
                            } else {
                                null
                            },
                        )
                    }
                }

                // 这一句是这一页最重要的话：用户会以为"不勾就不备份"等于"数据没了"。
                Text(
                    text = "不勾的项只是不进备份文件，本机数据一个字节都不动。" +
                        "刷新周期、安全规则、桌面图标、日志这些属于这台设备的偏好，" +
                        "不在清单里——跟着数据走，换台机器就是错的。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 24.dp),
                )
            }
        }
    }
}

/** 一行：图标位 + 标题 + 说明 + 开关；可下钻的那一项，行体与开关分开点。 */
@Composable
private fun ContentRow(
    kind: BackupContent.Kind,
    on: Boolean,
    excludedCount: Int,
    onToggle: (Boolean) -> Unit,
    onDrill: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = onDrill != null) { onDrill?.invoke() }
            .padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = kind.label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = if (excludedCount > 0) {
                    "${kind.note} · 已排除 $excludedCount 个"
                } else {
                    kind.note
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (excludedCount > 0) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        if (onDrill != null) {
            Text(
                text = "选择",
                style = MaterialTheme.typography.labelLarge,
                color = if (on) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                },
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        }
        Switch(checked = on, onCheckedChange = onToggle)
    }
}

/**
 * 工作区黑名单（二级页）。
 *
 * 勾上的**不进备份**。用户的原话是「可以选择某些工作区作为黑名单」——
 * 所以这一页的语义是"排除"，不是"只收这几个"。两者的差别在默认态：
 * 黑名单默认全空 = 全收，新加的工作区自动进；白名单默认全空 = 全不收，
 * 新加的要用户再进来勾一次。
 */
@Composable
private fun WorkspaceExcludeScreen(
    context: android.content.Context,
    excluded: Set<String>,
    onApply: (Set<String>) -> Unit,
    onBack: () -> Unit,
) {
    var draft by remember { mutableStateOf(excluded) }
    val dirs = remember {
        BackupContent.workspaceDirs(context).map { it to BackupContent.workspaceId(it, context) }
    }

    BackHandler(enabled = true) { onBack() }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = onBack)
                Text(
                    text = "排除的工作区",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
                Text(
                    text = "确定",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable { onApply(draft) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }
            Text(
                text = "勾上的工作区不进备份。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 10.dp),
            )

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                if (dirs.isEmpty()) {
                    Text(
                        text = "还没有工作区。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 24.dp),
                    )
                } else {
                    SettingsCard {
                        for ((index, pair) in dirs.withIndex()) {
                            if (index > 0) RowDivider(leading = 16.dp)
                            val (dir, id) = pair
                            val on = id in draft
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        draft = if (on) draft - id else draft + id
                                    }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = id,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = sizeHint(dir),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                                // 勾上 = 排除。这里用开关而不是勾选框，是因为它和上一页
                                // 那些开关表达的是同一件事（"要不要"），同一页里混两种控件会让人犹豫。
                                Switch(checked = on, onCheckedChange = { next ->
                                    draft = if (next) draft + id else draft - id
                                })
                            }
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/** 目录大小的粗估：只数文件数，不算字节。 */
private fun sizeHint(dir: java.io.File): String {
    // 不跟随链接：界面上报的"多少个文件"必须与真正会被装进备份的那一批一致，
    // 否则用户看到 12 个、包里却是 300 个（审查第 1 条）。
    val count = runCatching { walkFilesNoFollow(dir).size }.getOrDefault(0)
    return "$count 个文件"
}

/** 一份选择的 JSON 快照（给以后"随包带一份清单"用）。 */
internal fun BackupContent.Selection.toJson(): JSONObject = JSONObject()
    .put("on", org.json.JSONArray(BackupContent.Kind.entries.filter { it in on }.map { it.key }))
    .put("workspace_exclude", org.json.JSONArray(workspaceExclude.sorted()))
