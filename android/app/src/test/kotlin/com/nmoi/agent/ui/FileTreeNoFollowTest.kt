package com.nmoi.agent.ui

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 文件树工具的不跟随链接行为（审查第 1 条）。
 *
 * 这一组钉的是一件很朴素的事：**"判它是什么"和"动手"必须用同一套判据**。
 * 之前 `File.isFile` / `isDirectory` / `walkTopDown` / `deleteRecursively` 都跟随链接，
 * 于是"界面上看见的"和"实际会动的"是两批东西——
 * 导出会把链接目标装进包里、删除会删到链接指向的地方、遍历会被 `a -> .` 卡死。
 *
 * 每个用例都造一个**根外的诱饵目录**，然后断言"诱饵一个字节都没变"。
 * 只看"操作返回了什么"不够：那些操作经常返回成功，同时把根外的东西改了。
 */
class FileTreeNoFollowTest {

    private fun temp(): File = kotlin.io.path.createTempDirectory("nmoi-tree").toFile()

    /** 根外的一棵树，作为"不该被碰到"的诱饵。 */
    private fun bait(): File {
        val outside = temp()
        File(outside, "secret.txt").writeText("秘密")
        File(outside, "deep").mkdirs()
        File(outside, "deep/inside.txt").writeText("更深")
        return outside
    }

    @Test
    fun `遍历不跟随目录链接`() {
        val root = temp()
        File(root, "real.txt").writeText("a")
        val outside = bait()
        // `a -> .` 这种自指链接是 CI 卡 15 分钟的那一种（R-01）。
        Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())
        Files.createSymbolicLink(File(root, "out").toPath(), outside.toPath())

        val found = walkFilesNoFollow(root).map { it.name }.toSet()
        assertEquals(setOf("real.txt"), found)
    }

    @Test
    fun `遍历不跟随文件链接`() {
        val root = temp()
        val outside = bait()
        Files.createSymbolicLink(File(root, "link.txt").toPath(), File(outside, "secret.txt").toPath())

        assertTrue(walkFilesNoFollow(root).isEmpty())
        // 但链接本身要能被认出来——界面上得说得出"这里有一条链接"。
        assertTrue(isSymlink(File(root, "link.txt")))
    }

    @Test
    fun `判普通文件时不跟随链接`() {
        val root = temp()
        val outside = bait()
        val real = File(root, "real.txt").apply { writeText("x") }
        val link = File(root, "link.txt")
        Files.createSymbolicLink(link.toPath(), File(outside, "secret.txt").toPath())

        assertTrue(isRegularFileNoFollow(real))
        assertFalse(isRegularFileNoFollow(link))
    }

    @Test
    fun `判目录时不跟随链接`() {
        val root = temp()
        val outside = bait()
        val real = File(root, "sub").apply { mkdirs() }
        val link = File(root, "link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        assertTrue(isRealDirectory(real))
        assertFalse(isRealDirectory(link))
        // 对照：系统自带的判断会跟随，所以那些调用点必须换掉。
        assertTrue(link.isDirectory)
    }

    @Test
    fun `删除整棵树时不删链接目标`() {
        val root = temp()
        val outside = bait()
        val target = File(root, "sessions").apply { mkdirs() }
        File(target, "tmp").mkdirs()
        File(target, "tmp/mine.txt").writeText("我的")
        Files.createSymbolicLink(File(target, "tmp/out").toPath(), outside.toPath())

        deleteTreeNoFollow(target)

        assertFalse(target.exists())
        // 关键：链接目标一个字节都不能少。
        assertEquals("秘密", File(outside, "secret.txt").readText())
        assertEquals("更深", File(outside, "deep/inside.txt").readText())
    }

    @Test
    fun `祖先检查拦住经由链接的路径`() {
        val root = temp()
        val outside = bait()
        File(root, "workspace").mkdirs()
        Files.createSymbolicLink(File(root, "workspace/link").toPath(), outside.toPath())

        // 正常路径：放行。
        assertTrue(ancestorsStayInside(root, "workspace/a/b.txt"))
        // 经由链接：拒。这一条就是审查 1.2 那个绕过的判据——
        // `workspace/link/sub/file` 的父目录 `sub` 不存在，旧代码"父目录不存在就放行"。
        assertFalse(ancestorsStayInside(root, "workspace/link/sub/file"))
        assertFalse(ancestorsStayInside(root, "workspace/link/secret.txt"))
    }

    @Test
    fun `祖先检查拦住"存在但不是目录"的中间段`() {
        val root = temp()
        File(root, "workspace").mkdirs()
        File(root, "workspace/afile").writeText("x")

        assertTrue(ancestorsStayInside(root, "workspace/afile/deep.txt").not())
    }

    @Test
    fun `祖先检查对缺失的中间段放行`() {
        val root = temp()
        // 什么都不存在：那是"新建"，`mkdirs` 会建出真目录，没有可跟随的东西。
        assertTrue(ancestorsStayInside(root, "a/b/c/file.txt"))
    }

    @Test
    fun `没有链接的树照样走完`() {
        // 换了实现之后，正常目录必须一个不漏——否则"防链接"会顺手改坏正常路径。
        //
        // 断言的是**集合**而不是"与 walkTopDown 逐项相同"：`walkFileTree` 与
        // `walkTopDown` 的遍历顺序本来就不保证一致（前者按目录项顺序 DFS，
        // 后者按 `listFiles` 的顺序），拿顺序当判据测的是实现细节。
        // 真要在意的是"该看见的都看见了"和"没有多出来"。
        val root = temp()
        File(root, "a/b").mkdirs()
        File(root, "a/one.txt").writeText("1")
        File(root, "a/b/two.txt").writeText("2")
        File(root, "top.txt").writeText("3")

        val ours = walkFilesNoFollow(root).map { it.name }.toSet()
        assertEquals("漏了或多了：$ours", setOf("one.txt", "two.txt", "top.txt"), ours)

        val old = root.walkTopDown().filter { it.isFile }.map { it.name }.toSet()
        assertEquals("与旧实现的集合不一致：old=$old ours=$ours", old, ours)
    }

    @Test
    fun `平台不支持符号链接时跳过`() {
        // 这一组全部依赖 `Files.createSymbolicLink`。Windows 上要管理员权限，
        // 拿不到时不能变成"红了但什么都没测"——那是假红。
        val probe = temp()
        val ok = runCatching {
            Files.createSymbolicLink(File(probe, "probe").toPath(), File(probe, "target").toPath())
        }.isSuccess
        assumeTrue("这个平台建不了符号链接，跳过", ok)
    }
}
