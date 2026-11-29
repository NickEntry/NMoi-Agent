package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 备份清单的**反查**（D471）：包内相对路径 → 属于哪一项。
 *
 * 为什么这一条要单独钉：导出与导入共用同一份清单，但一个走"项 → 目录"、一个走
 * "路径 → 项"。两处一旦对不上，症状是"勾着密钥导出、包里没有密钥"，
 * 而那时用户已经在另一台手机上了——最晚才发现、也最贵的那类错。
 *
 * 真发生过一次：`vault` 在清单上默认开着，`dirsOf` 里却没有它，
 * 于是勾着导出、包里一个密钥都没有。这一条用例是那时候补的。
 */
class BackupContentTest {

    @Test
    fun `单文件按名字归项`() {
        assertEquals(BackupContent.Kind.Chat, BackupContent.kindOf("nmoi.db"))
        assertEquals(BackupContent.Kind.Chat, BackupContent.kindOf("nmoi.db-wal"))
        assertEquals(BackupContent.Kind.Chat, BackupContent.kindOf("nmoi.db-shm"))
        assertEquals(BackupContent.Kind.Lorebook, BackupContent.kindOf("lorebook.json"))
        assertEquals(BackupContent.Kind.Drafts, BackupContent.kindOf("new-draft.json"))
    }

    @Test
    fun `目录按第一段归项`() {
        assertEquals(BackupContent.Kind.Skills, BackupContent.kindOf("skills/foo/SKILL.md"))
        assertEquals(BackupContent.Kind.Vault, BackupContent.kindOf("vault/keys.json"))
        assertEquals(BackupContent.Kind.Voice, BackupContent.kindOf("voice/a.bin"))
        assertEquals(BackupContent.Kind.Envir, BackupContent.kindOf("envir/rootfs/etc/passwd"))
        assertEquals(BackupContent.Kind.Logs, BackupContent.kindOf("logs/request.log"))
        assertEquals(
            BackupContent.Kind.Workspace,
            BackupContent.kindOf("workspaces/w1/a.txt"),
        )
    }

    /** 会话目录里两件事共用一棵树，靠 `/tmp/` 分开。 */
    @Test
    fun `会话的临时文件与附件分开`() {
        assertEquals(
            BackupContent.Kind.SessionFiles,
            BackupContent.kindOf("sessions/s1/images/a.png"),
        )
        assertEquals(
            BackupContent.Kind.SessionTemp,
            BackupContent.kindOf("sessions/s1/tmp/scratch.bin"),
        )
    }

    /** 认不出的不猜：导入时它会进 `unknown` 被点名，而不是悄悄落到某一项里。 */
    @Test
    fun `认不出的返回空`() {
        assertNull(BackupContent.kindOf("something-else.txt"))
        assertNull(BackupContent.kindOf(""))
        assertNull(BackupContent.kindOf("security.json"))
        // 不能因为前缀像就归到 lorebook：那是另一个文件。
        assertNull(BackupContent.kindOf("lorebook-backup.json"))
    }

    /** 工作区路径的第一段就是它的名字（黑名单拿它比）。 */
    @Test
    fun `工作区路径的第一段就是它的名字`() {
        assertEquals("workspace", BackupContent.workspaceIdOf("workspace/a.txt"))
        assertEquals("w1", BackupContent.workspaceIdOf("workspaces/w1/a/b.txt"))
        assertNull(BackupContent.workspaceIdOf("skills/a.md"))
        assertNull(BackupContent.workspaceIdOf("workspace"))
    }
}