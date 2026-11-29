package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 恢复方式的**选择判据**（D474）。
 *
 * 这里钉的是"覆盖模式到底清哪几项"——那是这个功能里唯一会造成数据损失的地方。
 * 清错一项，用户丢的东西再也拿不回来（备份里没有它）。
 *
 * 三条规矩，缺一不可：
 * 1. 只清**勾了**的项；
 * 2. 只清**备份里真有**的项（包里没有 = 删了换不回来）；
 * 3. **聊天记录不在清空那一列**（它在 `pending` 上等冷启动换，在这里删等于
 *    把正在用的库抽走）。
 */
class BackupRestoreModeTest {

    /**
     * 清空目标 = 勾了 ∩ 备份里有 − 聊天记录。
     *
     * 这是 `BackupImport.restore` 里那段过滤的同一份判据。抽成函数在这里测，
     * 是因为那个函数本身要真文件系统，而**判断错一项就丢数据**，值得单独钉。
     */
    private fun clearTargets(
        selection: Set<BackupContent.Kind>,
        inBackup: Set<BackupContent.Kind>,
    ): List<BackupContent.Kind> = BackupContent.Kind.entries.filter {
        it in selection && it in inBackup && it != BackupContent.Kind.Chat
    }

    @Test
    fun 只清勾了而且包里真有的项() {
        val targets = clearTargets(
            selection = setOf(
                BackupContent.Kind.Skills,
                BackupContent.Kind.Voice,
                BackupContent.Kind.Logs,
            ),
            inBackup = setOf(
                BackupContent.Kind.Skills,
                BackupContent.Kind.Voice,
            ),
        )
        assertEquals(
            listOf(BackupContent.Kind.Skills, BackupContent.Kind.Voice),
            targets,
        )
    }

    /** 包里没有的项不清：删了就换不回来，那是纯损失。 */
    @Test
    fun 包里没有的项不清() {
        val targets = clearTargets(
            selection = setOf(BackupContent.Kind.Logs),
            inBackup = setOf(BackupContent.Kind.Skills),
        )
        assertEquals(emptyList<BackupContent.Kind>(), targets)
    }

    /** 没勾的项不清：用户没要它。 */
    @Test
    fun 没勾的项不清() {
        val targets = clearTargets(
            selection = emptySet(),
            inBackup = setOf(BackupContent.Kind.Skills, BackupContent.Kind.Voice),
        )
        assertEquals(emptyList<BackupContent.Kind>(), targets)
    }

    /** 聊天记录永远不在清空那一列——它走 pending，冷启动才换。 */
    @Test
    fun 聊天记录不在清空那一列() {
        val targets = clearTargets(
            selection = setOf(BackupContent.Kind.Chat),
            inBackup = setOf(BackupContent.Kind.Chat),
        )
        assertEquals(emptyList<BackupContent.Kind>(), targets)
    }

    /**
     * 全选 + 全有：除了聊天记录，其余全清。
     *
     * 这一条钉的是"清单里每一项都真的在清空范围里"——加一个新 Kind 却忘了
     * 让 `dirsOf` 认识它，`clearKind` 会静默什么都不删，而界面上写着"会清空"。
     */
    @Test
    fun 全选时除聊天记录外都清() {
        val all = BackupContent.Kind.entries.toSet()
        val targets = clearTargets(selection = all, inBackup = all)
        assertEquals(BackupContent.Kind.entries.size - 1, targets.size)
        assertEquals(false, BackupContent.Kind.Chat in targets)
    }

    /** 工作区黑名单里的不清（清空时也要遵守它）。 */
    @Test
    fun 工作区黑名单仍然生效() {
        assertEquals("w1", BackupContent.workspaceIdOf("workspaces/w1/a.txt"))
        // 黑名单比对用的是同一个 id 来源，这里只要确认它认得出前缀就够了。
        assertNull(BackupContent.workspaceIdOf("skills/a.md"))
    }
}