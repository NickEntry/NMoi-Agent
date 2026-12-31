package com.nmoi.agent.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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

/**
 * 备份与恢复（D475）。
 *
 * 用户 2026-11-30：「备份相关的东西应该在设置页弄一个"备份&恢复"子页，
 * 这个子页在"存储"的下方」。
 *
 * # 这一页与「存储」的分界
 *
 * 存储页回答"这台设备的空间都被谁占了"，它管的是**清**；这一页回答"怎么把它带走、
 * 怎么搬回来"，它管的是**搬**。以前备份挤在存储页最上面一张卡里，两件事混在一起——
 * 用户想找备份时得先想到"存储"，而那是最不像"备份"的一个词。
 *
 * # 三件事，按顺序摆
 *
 * 1. 现在会带走什么（一行入口 → 内容清单）
 * 2. 导出（一颗按钮）
 * 3. 恢复（一颗按钮，选完文件才问方式）
 *
 * 顺序不能反：导出之前先让人看清"带走什么"，恢复之前也先看清同一份清单——
 * 那一份选择同时决定两个方向（D464）。
 */
@Composable
internal fun BackupScreen(
    onBack: () -> Unit,
    onOpenContent: () -> Unit,
    onOpenOtherApps: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    /** 选完文件之后、确认之前的那一份（D471）。 */
    var pending by remember { mutableStateOf<Pair<File, BackupImport.Inspection>?>(null) }
    var restoring by remember { mutableStateOf(false) }
    // 每次打开都回到"合并"：覆盖会删东西，不该被记住（D474）。
    var restoreMode by remember { mutableStateOf(BackupImport.Mode.Merge) }
    // 清单的摘要要在从内容页回来之后重读：用户可能刚改过。
    var summary by remember { mutableStateOf(BackupContent.load(context).summary()) }
    /** 导出方式的选择框（D575）。null = 不显示。 */
    var exportChoice by remember { mutableStateOf(false) }
    /** 已经选了"加密导出"，正在输密码。 */
    var exportPassword by remember { mutableStateOf<String?>(null) }
    /** 导入时正在输密码的那一份包（D575）。null = 不显示密码框。 */
    var passwordFor by remember { mutableStateOf<File?>(null) }
    /** 输对了的密码。`restore` 要再解一次外层，所以不能只在 inspect 那一下用。 */
    var restorePassword by remember { mutableStateOf<String?>(null) }
    /** 密码框里那一句错（null = 还没错过）。 */
    var passwordProblem by remember { mutableStateOf<String?>(null) }

    // 这一次导出用的密码（null = 不加密）。由"加密导出"那条路在启动 SAF 之前设好。
    var exportPasswordInUse by remember { mutableStateOf<String?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-7z-compressed"),
    ) { uri ->
        val password = exportPasswordInUse
        exportPasswordInUse = null
        if (uri == null) {
            busy = null
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val selection = BackupContent.load(context)
            busy = "正在备份…"
            val temp = File(context.cacheDir, "nmoi-backup-${System.currentTimeMillis()}.7z")
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val report = BackupExport.run(
                        context = context,
                        dest = temp,
                        selection = selection,
                        password = password,
                    ) { step ->
                        busy = step
                    }.getOrElse { error(it.message ?: "备份失败") }
                    val out = context.contentResolver.openOutputStream(uri)
                        ?: error("打不开目标文件")
                    out.use { stream -> temp.inputStream().use { it.copyTo(stream) } }
                    "已备份 ${report.kinds} 项 · ${report.entries} 个文件 · " +
                        formatBytes(report.bytes) +
                        backupSuffix(report)
                }.also {
                    if (temp.exists()) temp.delete()
                }
            }
            busy = null
            notice = result.fold(onSuccess = { it }, onFailure = { "备份失败：${it.message}" })
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = "正在读备份包…"
            // 临时文件谁持有谁清（S11）：只有交接给 `pending` / `passwordFor` 才算交出去。
            var owned: File? = null
            try {
                val picked = withContext(Dispatchers.IO) {
                    runCatching {
                        // 从 SAF 复制到缓存：原生层要真路径，content uri 不是路径。
                        val temp = File(context.cacheDir, "nmoi-import-${System.currentTimeMillis()}.7z")
                        owned = temp
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            temp.outputStream().use { output -> input.copyTo(output) }
                        } ?: error("打不开选中的文件")
                        temp
                    }
                }
                picked.fold(
                    onSuccess = { file ->
                        // 预检期间仍然占着 `busy`（S11）：不然第二次选择会和这一份撞写 `pending`。
                        val inspected = withContext(Dispatchers.IO) {
                            BackupImport.inspect(context, file)
                        }
                        inspected.fold(
                            onSuccess = { inspection ->
                                pending = file to inspection
                                owned = null
                            },
                            onFailure = { failure ->
                                if (failure is BackupImport.NeedsPassword) {
                                    // 加密包：先要密码。**文件留着**——用户输完密码要接着用。
                                    passwordFor = file
                                    owned = null
                                    notice = null
                                } else {
                                    notice = "读不了这个包：${failure.message}"
                                }
                            },
                        )
                    },
                    onFailure = { notice = "导入失败：${it.message}" },
                )
            } finally {
                owned?.let { file -> runCatching { file.delete() } }
                busy = null
            }
        }
    }

    // ---- 导出方式（D575）----
    if (exportChoice) {
        ExportChoiceDialog(
            onPick = { choice ->
                exportChoice = false
                when (choice) {
                    ExportChoice.Plain -> exportLauncher.launch(BackupExport.suggestedName(false))
                    // 加密导出：先去输密码，输完才启动 SAF。
                    ExportChoice.Encrypted -> exportPassword = ""
                }
            },
            onCancel = { exportChoice = false },
        )
    }

    // ---- 导出密码（D575）----
    // `exportPassword != null` 表示正在输。空串是"刚打开"，null 是"没打开"——
    // 用 null 而不是 Boolean，是因为输完要把那一串带进 launcher 那一步。
    exportPassword?.let {
        ExportPasswordDialog(
            onConfirm = { password ->
                exportPassword = null
                // 密码记住，SAF 回来之后才真正开始导出（用户可能还要选目录）。
                exportPasswordInUse = password
                exportLauncher.launch(BackupExport.suggestedName(true))
            },
            // 返回 = 回到选方式那一步，不是整段取消：用户可能只是想改成直接导出。
            onBack = {
                exportPassword = null
                exportChoice = true
            },
        )
    }

    // ---- 导入密码（D575）----
    passwordFor?.let { file ->
        ImportPasswordDialog(
            fileName = file.name,
            busy = busy != null,
            problem = passwordProblem,
            onTry = { password ->
                scope.launch {
                    busy = "正在试密码…"
                    passwordProblem = null
                    // 真解一次：密码对不对只有解了才知道（GCM 没有"校验位"这种东西）。
                    //
                    // `inspect` 自己会解开外层再读清单，所以这里不需要先探一次——
                    // 探一次等于解密两遍，而每遍都是几百毫秒的 PBKDF2。
                    val result = withContext(Dispatchers.IO) {
                        BackupImport.inspect(context, file, password)
                    }
                    busy = null
                    result.fold(
                        onSuccess = { inspection ->
                            // 解开了：记住密码（restore 要再解一次），进确认页。
                            restorePassword = password
                            passwordFor = null
                            pending = file to inspection
                        },
                        onFailure = { failure ->
                            passwordProblem = when (failure) {
                                is BackupCrypto.WrongPassword ->
                                    "密码不对（也可能是这份备份被改过）"
                                is BackupCrypto.Corrupt -> "这份备份不完整：${failure.message}"
                                else -> failure.message ?: "解不开"
                            }
                        },
                    )
                }
            },
            onCancel = {
                // 用户要的：取消就不导入，并且把残留清掉。
                passwordFor = null
                passwordProblem = null
                restorePassword = null
                runCatching { if (file.exists()) file.delete() }
                notice = "已取消，那份备份没有导入"
            },
        )
    }

    pending?.let { (file, inspection) ->
        BackupRestoreConfirm(
            inspection = inspection,
            selection = BackupContent.load(context),
            mode = restoreMode,
            busy = restoring,
            onMode = { if (!restoring) restoreMode = it },
            onCancel = {
                if (!restoring) {
                    file.delete()
                    pending = null
                }
            },
            onConfirm = {
                scope.launch {
                    restoring = true
                    val selection = BackupContent.load(context)
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            BackupImport.restore(
                                context = context,
                                source = file,
                                selection = selection,
                                mode = restoreMode,
                                password = restorePassword,
                            ) { step ->
                                busy = step
                            }.getOrElse { error(it.message ?: "恢复失败") }
                        }
                    }
                    restoring = false
                    busy = null
                    pending = null
                    restoreMode = BackupImport.Mode.Merge
                    // 密码用完就丢：它不该在这台机器上多活一秒。
                    restorePassword = null
                    passwordProblem = null
                    runCatching { file.delete() }
                    notice = result.fold(
                        onSuccess = { restoreNotice(it) },
                        onFailure = { "恢复失败：${it.message}" },
                    )
                    // 库换没换、写回了几个文件：两处数字都要重读一遍。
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
                    text = "备份&恢复",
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
                // ---- 会带走什么（一份清单，两个方向）----
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = onOpenContent)
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "备份与导入内容",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = summary,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                            Icon(
                                imageVector = ActionIcons.ChevronRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                ActionCard(
                    title = busy ?: "导出备份",
                    enabled = busy == null,
                    onClick = { exportChoice = true },
                )

                ActionCard(
                    title = "从备份恢复",
                    enabled = busy == null,
                    danger = BackupImport.hasPendingDatabase(context),
                    onClick = { importLauncher.launch(arrayOf("*/*")) },
                )

                // 待换的库：**要给一个出口**（D479 / 计划 §B.5）。
                //
                // 它会一直躺在 `filesDir` 里等下次冷启动换。换不进去（库坏了、被占着）
                // 或者用户导完再没重启过，它就永远在那儿——而没有任何入口能指出它存在，
                // 那正好撞在铁律 ②（不许有看不见的东西）上。
                val waitingDb = remember(notice) { BackupImport.pendingDatabase(context.filesDir) }
                if (waitingDb != null) {
                    Text(
                        text = "有一份导入的库在等下次启动换进去" +
                            "（${formatBytes(waitingDb.length())}）。现在这一份还在用。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                    // 上一次为什么没换进去（D489）：没有这一行，用户只看到"还在等"，
                    // 看不出它已经试过一次、也看不出卡在哪一步。
                    val problem = remember(notice) { BackupImport.pendingProblem(context) }
                    if (problem != null) {
                        Text(
                            text = "上次没换成 · $problem",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                    Text(
                        text = "放弃它",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .padding(horizontal = 4.dp, vertical = 4.dp)
                            .clickable {
                                val freed = BackupImport.discardPendingDatabase(context.filesDir)
                                BackupImport.forgetPendingProblem(context)
                                notice = "已放弃那份待换的库，收回 ${formatBytes(freed)}"
                            },
                    )
                }

                ActionCard(
                    title = "从其他应用导入",
                    enabled = busy == null,
                    onClick = onOpenOtherApps,
                )

                if (BackupImport.hasPreviousDatabase(context)) {
                    // 新库刚换进来、还没被确认能开时才会看到这一行。
                    Text(
                        text = "上一次导入之前的库还留着（nmoi.db.restore-previous）。" +
                            "新库能正常打开之后会自动删掉。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                // 这两句原来是挂在按钮下面的说明，现在收在页尾（D485）：
                // 它们是"用之前要扫一眼"的事，不是"这一颗按钮在做什么"。
                Text(
                    text = "导出的是 .7z，数据库走 SQLite 备份 API 并在副本上校验过才发布；" +
                        "恢复会先读清单给你看，确认之后才写回。\n" +
                        "密钥会进备份，但只有这台机器解得开——换机之后要重填。\n" +
                        "不加密的备份是明文的：里面有全部聊天记录。要带走或放到网盘，" +
                        "选「加密导出」；密码不保存，忘了就打不开了。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/**
 * 一颗动作。**整张卡可点**，只有标题，没有说明小字。
 *
 * 为什么去掉那句说明（用户 2026-12-01）：一张卡里两行字、三张卡连着排，
 * 说明那段把一屏撑满而信息量几乎为零——"导出备份"这四个字已经说完了。
 * 需要细看的那几句（密钥换机要重填、合并会跳过哪些）留在页面末尾，不跟着每一颗按钮走。
 *
 * `enabled=false` 时灰着，不接点击。
 */
@Composable
private fun ActionCard(
    title: String,
    enabled: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = when {
                !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                danger -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.primary
            },
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 18.dp),
        )
    }
}

/** 导出结果后面那半句（D596）：没选聊天记录时不能写"数据库已校验"。 */
internal fun backupSuffix(report: BackupExport.Report): String {
    val parts = mutableListOf<String>()
    if (report.encrypted) parts.add("已加密")
    if (report.databaseChecked) parts.add("数据库已校验")
    return if (parts.isEmpty()) "" else "（" + parts.joinToString("，") + "）"
}
