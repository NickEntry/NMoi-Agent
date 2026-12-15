package com.nmoi.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

/**
 * 备份的加密流程（D575）：三块弹窗，都走 [OverlayWindow]。
 *
 * # 为什么分三块而不是一块
 *
 * 三件事、三种结论，混在一起会让"返回"的含义变糊：
 *
 * 1. **选方式**：直接导出 / 加密导出。返回 = 什么都不做。
 * 2. **输密码（导出）**：空密码不能继续；返回 = 回到选方式那一步（还能改成直接导出）。
 * 3. **输密码（导入）**：解不开就停在这儿，**不进入导入流程**；取消 = 整份包丢掉。
 *
 * 第 3 条是用户 2026-12-15 明确要的：「取消或者失败的话就不会进行导入流程
 * （然后把残留文件清理，如果有）」。
 */

/** 导出方式：直接 / 加密。 */
internal enum class ExportChoice(val label: String) {
    Plain("直接导出"),
    Encrypted("加密导出"),
}

/**
 * 选导出方式。
 *
 * 两颗按钮，一颗动作：点了才往下走。**不在这里输密码**——先选方式再输密码，
 * 是因为"突然不想加密了"要在输密码之前就能返回（用户原话）。
 */
@Composable
internal fun ExportChoiceDialog(
    onPick: (ExportChoice) -> Unit,
    onCancel: () -> Unit,
) {
    OverlayWindow(onDismiss = onCancel, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "怎么导出？",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "加密之后要用同一个密码才打得开；密码不存，忘了就没了。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Column(
                    modifier = Modifier.padding(top = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (choice in ExportChoice.entries) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickableRow { onPick(choice) }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = choice.label,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
                DialogActions(
                    confirm = null,
                    cancelLabel = "返回",
                    onCancel = onCancel,
                )
            }
        }
    }
}

/**
 * 输密码（导出）。
 *
 * `onConfirm` 只在**密码非空**时可用——空密码的"加密备份"比不加密更糟，
 * 因为用户会以为它安全。这一条在 [BackupCrypto.encrypt] 里还有一道。
 *
 * 返回 = 回到选方式那一步（不是直接关掉）：用户可能只是想改成直接导出。
 */
@Composable
internal fun ExportPasswordDialog(
    onConfirm: (String) -> Unit,
    onBack: () -> Unit,
) {
    var password by remember { mutableStateOf("") }
    val hint = BackupCrypto.strengthHint(password)
    val ready = password.isNotEmpty()

    OverlayWindow(onDismiss = onBack, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "给这份备份设个密码",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "密码不会被保存。换一台机器恢复时，要输同一串。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                ) {
                    BasicTextField(
                        value = password,
                        onValueChange = { password = it },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                    )
                }
                // 强度提示：**不拦**，只是让用户知道自己在选什么。
                hint?.let { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                DialogActions(
                    confirm = if (ready) "开始导出" else null,
                    cancelLabel = "返回",
                    onCancel = onBack,
                    onConfirm = { onConfirm(password) },
                )
            }
        }
    }
}

/**
 * 输密码（导入）。
 *
 * 与导出那块不同：这里**没有"返回上一步"**，只有"取消"——取消就是整份包不要了
 * （调用方负责删掉缓存里那份副本）。密码错了留在这一屏，说清是哪一种错。
 *
 * `onTry` 是异步的：解一次 600k 轮 PBKDF2 要几百毫秒，界面要能显示"正在试…"。
 */
@Composable
internal fun ImportPasswordDialog(
    fileName: String,
    busy: Boolean,
    problem: String?,
    onTry: (String) -> Unit,
    onCancel: () -> Unit,
) {
    var password by remember { mutableStateOf("") }
    val ready = password.isNotEmpty() && !busy

    OverlayWindow(onDismiss = if (busy) null else onCancel, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "这份备份加密了",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = fileName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                ) {
                    BasicTextField(
                        value = password,
                        onValueChange = { password = it },
                        singleLine = true,
                        enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                    )
                }
                // 失败的那一句要说清"重输还是换包"：密码错与包坏了在 GCM 里分不出来，
                // 所以两句一起给（见 `BackupCrypto.WrongPassword` 的注释）。
                problem?.let { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                DialogActions(
                    confirm = when {
                        busy -> "正在试…"
                        ready -> "解锁"
                        else -> null
                    },
                    cancelLabel = "取消",
                    onCancel = onCancel,
                    onConfirm = { if (ready) onTry(password) },
                )
            }
        }
    }
}

/** 弹窗底部那一排。`confirm = null` 时只剩取消（表示"这一步还不能确认"）。 */
@Composable
private fun DialogActions(
    confirm: String?,
    cancelLabel: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit = {},
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        Text(
            text = cancelLabel,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .clickableRow(onCancel)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
        if (confirm != null) {
            Text(
                text = confirm,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clickableRow(onConfirm)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

/**
 * 一行可点区域：最小 44dp 高 + 点击。
 *
 * 这几个弹窗里全是文字按钮，而文字本身只有 14sp 高——热区不够，
 * 手指按偏一格就点到别处。44 是 Android 的触达下限。
 */
private fun Modifier.clickableRow(onClick: () -> Unit): Modifier =
    this.heightIn(min = 44.dp).clickable(onClick = onClick)
