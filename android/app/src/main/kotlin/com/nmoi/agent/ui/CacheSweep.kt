package com.nmoi.agent.ui

import java.io.File

/**
 * 缓存清扫的判据（D479 / D489）：**只按前缀**，不看时间。
 *
 * # 为什么不能按时间删
 *
 * 这些目录里是聊天记录与密钥的**明文副本**：`nmoi-restore-*` 是解开的包、
 * `nmoi-backup-stage-*` 是导出时的暂存、`nmoi-import-*` 是导入时的包与解包目录。
 * 它们在 `finally` 里会删，但页面被杀、进程被系统收掉、导入到一半断电——
 * 那些路径上没人跑 `finally`。
 *
 * 按时间删会在"刚导入到一半 App 被杀、马上重开"时删掉**正在用的那一份**。
 * 前缀只匹配我们自己造的名字，用户数据一个都不碰。
 *
 * # 为什么单独一份
 *
 * 它是一段**能单独测**的逻辑：不碰 Android、不碰库、只碰 `File`。
 * 混在 `BackupImport` 里就只能靠真机验，而"删错东西"这种事不该等到真机。
 */
internal object CacheSweep {

    /**
     * 三个前缀，对应三处调用点：
     *
     * - `nmoi-restore-`：`BackupImport` 解开备份包之后的目录；
     * - `nmoi-backup-stage-`：`BackupScreen` 导出时的暂存目录；
     * - `nmoi-import-`：`BackupScreen` 从 SAF 复制过来的 `.7z`、`KelivoImport` 的
     *   `.zip` 与它的解包目录。
     *
     * **带连字符**：`nmoi-restore` 少一个连字符就不是我们的名字。
     */
    val prefixes: List<String> = listOf("nmoi-restore-", "nmoi-backup-stage-", "nmoi-import-")

    fun matches(name: String): Boolean = prefixes.any { name.startsWith(it) }

    /**
     * 扫一遍 `cacheDir`，删掉前缀命中的条目（文件与目录都算）。
     *
     * 返回删掉了几个。目录不存在（用户清了缓存）返回 0，不抛——
     * 启动路径上抛一个异常会把开库闸一起带下去。
     */
    fun sweep(cacheDir: File): Int {
        val entries = cacheDir.listFiles() ?: return 0
        var removed = 0
        for (entry in entries) {
            if (!matches(entry.name)) continue
            // 不跟随链接：缓存目录里若被放进一个指向别处的链接，跟着删就是删别人的东西。
            val gone = runCatching {
                deleteTreeNoFollow(entry)
                !entry.exists()
            }.getOrDefault(false)
            if (gone) removed += 1
        }
        return removed
    }
}
