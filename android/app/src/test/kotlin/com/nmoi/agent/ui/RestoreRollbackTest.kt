package com.nmoi.agent.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖导入的回滚副本（D630）。
 *
 * 这里钉的是"清掉旧文件之前先留一份、写完才丢"这件事的纯文件部分：
 * 清哪些路径、怎么搬、怎么搬回去、清单怎么读回来。它不碰 Android，
 * 所以能在 JVM 上真跑——而这一份一旦算错，丢的是用户手里唯一的那份旧数据。
 */
class RestoreRollbackTest {

    private fun tempDir(prefix: String): File =
        kotlin.io.path.createTempDirectory(prefix).toFile()

    private fun write(root: File, rel: String, text: String) {
        val file = File(root, rel)
        file.parentFile?.mkdirs()
        file.writeText(text)
    }

    private fun selection(
        vararg kinds: BackupContent.Kind,
        exclude: Set<String> = emptySet(),
    ) = BackupContent.Selection(on = kinds.toSet(), workspaceExclude = exclude)

    private fun plan(
        kinds: List<BackupContent.Kind> = emptyList(),
        workspaceExclude: Set<String> = emptySet(),
        backupWorkspaces: Set<String> = emptySet(),
        manifestExclude: Set<String> = emptySet(),
    ) = RestoreRollback.Plan(kinds, workspaceExclude, backupWorkspaces, manifestExclude)

    /** 会话附件与临时文件共用 `sessions/`：两个开关各管各的，清错就是多删。 */
    @Test
    fun `会话附件与临时文件按开关分开清`() {
        val root = tempDir("nmoi-clear")
        write(root, "sessions/s1/images/a.png", "png")
        write(root, "sessions/s1/tmp/b.bin", "tmp")
        write(root, "skills/foo/SKILL.md", "md")

        assertEquals(
            listOf("sessions/s1/images/a.png"),
            RestoreRollback.clearPaths(
                root,
                BackupContent.Kind.SessionFiles,
                selection(BackupContent.Kind.SessionFiles),
                emptySet(),
                emptySet(),
            ),
        )
        assertEquals(
            listOf("sessions/s1/tmp/b.bin"),
            RestoreRollback.clearPaths(
                root,
                BackupContent.Kind.SessionTemp,
                selection(BackupContent.Kind.SessionTemp),
                emptySet(),
                emptySet(),
            ),
        )
        assertEquals(
            setOf("sessions/s1/images/a.png", "sessions/s1/tmp/b.bin"),
            RestoreRollback.clearPaths(
                root,
                BackupContent.Kind.SessionFiles,
                selection(BackupContent.Kind.SessionFiles, BackupContent.Kind.SessionTemp),
                emptySet(),
                emptySet(),
            ).toSet(),
        )
    }

    /** 工作区：只清包里真的收了、且两侧黑名单都没排除的那几个。 */
    @Test
    fun `工作区只清包里收了而且没被排除的那几个`() {
        val root = tempDir("nmoi-clear-ws")
        write(root, "workspace/a.txt", "a")
        write(root, "workspaces/w1/b.txt", "b")
        write(root, "workspaces/w2/c.txt", "c")

        assertEquals(
            setOf("workspace/a.txt", "workspaces/w2/c.txt"),
            RestoreRollback.clearPaths(
                root,
                BackupContent.Kind.Workspace,
                selection(BackupContent.Kind.Workspace, exclude = setOf("w1")),
                backupWorkspaces = setOf("workspace", "w1", "w2"),
                manifestExclude = emptySet(),
            ).toSet(),
        )
        // 包里没收 w2：删了换不回来，不清。
        assertEquals(
            listOf("workspace/a.txt"),
            RestoreRollback.clearPaths(
                root,
                BackupContent.Kind.Workspace,
                selection(BackupContent.Kind.Workspace),
                backupWorkspaces = setOf("workspace"),
                manifestExclude = emptySet(),
            ),
        )
    }

    /** 草稿文字不在文件清单里（它活在 SharedPreferences 里，由 DraftBackup 处理）。 */
    @Test
    fun `草稿不在清空路径里`() {
        val root = tempDir("nmoi-clear-drafts")
        write(root, "draft-s1.json", "{\"text\":\"x\"}")
        assertEquals(
            emptyList<String>(),
            RestoreRollback.clearPaths(
                root,
                BackupContent.Kind.Drafts,
                selection(BackupContent.Kind.Drafts),
                emptySet(),
                emptySet(),
            ),
        )
    }

    /** 搬走 → 搬回：内容一个字节不差，原位置也回来了。 */
    @Test
    fun `旧文件搬进回滚目录再搬回去`() {
        val root = tempDir("nmoi-rollback")
        write(root, "skills/a.md", "A")
        write(root, "logs/x.log", "X")
        val dir = RestoreRollback.begin(
            root,
            plan(listOf(BackupContent.Kind.Skills, BackupContent.Kind.Logs)),
        )

        assertTrue(RestoreRollback.stash(root, dir, "skills/a.md"))
        assertTrue(RestoreRollback.stash(root, dir, "logs/x.log"))
        assertFalse(File(root, "skills/a.md").exists())
        assertFalse(File(root, "logs/x.log").exists())
        assertEquals(setOf("skills/a.md", "logs/x.log"), RestoreRollback.stashedRels(dir))
        assertEquals(2, RestoreRollback.stashedCount(dir))

        assertEquals(2, RestoreRollback.restoreStashed(root, dir))
        assertEquals("A", File(root, "skills/a.md").readText())
        assertEquals("X", File(root, "logs/x.log").readText())
        assertEquals(0, RestoreRollback.stashedCount(dir))
    }

    /** 搬回两遍结果一样：回滚重跑不会把已经回去的文件弄丢。 */
    @Test
    fun `搬回两遍结果一样`() {
        val root = tempDir("nmoi-twice")
        write(root, "skills/a.md", "A")
        val dir = RestoreRollback.begin(root, plan(listOf(BackupContent.Kind.Skills)))
        RestoreRollback.stash(root, dir, "skills/a.md")

        assertEquals(1, RestoreRollback.restoreStashed(root, dir))
        assertEquals(0, RestoreRollback.restoreStashed(root, dir))
        assertEquals("A", File(root, "skills/a.md").readText())
    }

    /** 提交之后回滚目录与收尾目录都不在了，新写的那份留着。 */
    @Test
    fun `提交之后回滚目录不在了`() {
        val root = tempDir("nmoi-commit")
        write(root, "skills/a.md", "旧")
        val dir = RestoreRollback.begin(root, plan(listOf(BackupContent.Kind.Skills)))
        RestoreRollback.stash(root, dir, "skills/a.md")
        write(root, "skills/a.md", "新")

        assertTrue(RestoreRollback.commit(root))
        assertFalse(RestoreRollback.dirOf(root).exists())
        assertFalse(RestoreRollback.doneOf(root).exists())
        assertEquals("新", File(root, "skills/a.md").readText())
    }

    /** 只剩收尾的 `.done` 目录：启动时清掉，不去动别的。 */
    @Test
    fun `收尾目录会被清掉`() {
        val root = tempDir("nmoi-done")
        val done = RestoreRollback.doneOf(root)
        done.mkdirs()
        write(done, "files/skills/a.md", "旧")
        write(root, "skills/a.md", "新")

        assertTrue(RestoreRollback.sweepDone(root))
        assertFalse(done.exists())
        assertEquals("新", File(root, "skills/a.md").readText())
        assertFalse(RestoreRollback.sweepDone(root))
    }

    /** 清单读得回来：清哪几项、按什么过滤，回滚时全靠它重算。 */
    @Test
    fun `清单读得回来`() {
        val root = tempDir("nmoi-plan")
        val original = plan(
            kinds = listOf(BackupContent.Kind.Skills, BackupContent.Kind.SessionTemp),
            workspaceExclude = setOf("w1"),
            backupWorkspaces = setOf("workspace", "w2"),
            manifestExclude = setOf("w3"),
        )
        val dir = RestoreRollback.begin(root, original)
        assertEquals(original, RestoreRollback.readPlan(dir))
    }

    /** 准备阶段与写回阶段分得开：没有 `writing` 标记时回滚不许删新文件。 */
    @Test
    fun `准备阶段与写回阶段分得开`() {
        val root = tempDir("nmoi-phase")
        val dir = RestoreRollback.begin(root, plan(listOf(BackupContent.Kind.Skills)))
        assertFalse(RestoreRollback.inWriting(dir))
        assertFalse(RestoreRollback.pendingMarked(dir))

        RestoreRollback.markWriting(dir)
        RestoreRollback.markPending(dir)
        assertTrue(RestoreRollback.inWriting(dir))
        assertTrue(RestoreRollback.pendingMarked(dir))
    }

    /** 草稿文字快照：读回来是同一份键与内容。 */
    @Test
    fun `草稿文字快照读得回来`() {
        val root = tempDir("nmoi-drafts")
        val dir = RestoreRollback.begin(root, plan(listOf(BackupContent.Kind.Drafts)))
        val texts = mapOf("s1" to "第一段", "__new__" to "新会话")
        RestoreRollback.writeDraftPrefs(dir, texts)

        assertTrue(RestoreRollback.hasDraftPrefs(dir))
        assertEquals(texts, RestoreRollback.readDraftPrefs(dir))
    }

    /** 草稿文件是**复制**一份进回滚目录：原件不动（附件字节还挂在它上面）。 */
    @Test
    fun `草稿文件是复制一份进回滚目录`() {
        val root = tempDir("nmoi-draftfile")
        write(root, "draft-s1.json", "{\"text\":\"旧\"}")
        val dir = RestoreRollback.begin(root, plan(listOf(BackupContent.Kind.Drafts)))

        assertTrue(RestoreRollback.snapshotDraftFile(root, dir, "draft-s1.json"))
        assertTrue(File(root, "draft-s1.json").isFile)
        assertEquals(listOf("draft-s1.json"), RestoreRollback.draftFiles(dir))
        assertEquals(
            "{\"text\":\"旧\"}",
            RestoreRollback.draftSource(dir, "draft-s1.json").readText(),
        )
    }
}
