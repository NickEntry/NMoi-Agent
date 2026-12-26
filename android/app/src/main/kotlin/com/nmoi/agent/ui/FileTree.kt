package com.nmoi.agent.ui

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * 递归删一棵树，**不跟随符号链接**。
 *
 * `File.deleteRecursively()` 会跟随：rootfs 里有 `var/run -> /run` 这种绝对链接，
 * 跟随一下就是在删容器外面的东西；工作区里同样可能是模型自己建的链接。
 * `walkFileTree` 默认不跟随，所以两处都用这一份。
 */
internal fun deleteTreeNoFollow(root: File) {
    if (!root.exists()) return
    Files.walkFileTree(
        root.toPath(),
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                NLog.w("FileTree", "删除失败：$file（${exc.message}）")
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        },
    )
}

/**
 * 把一棵树里的**普通文件**按顺序交出来，**不跟随符号链接**。
 *
 * `File.walkTopDown()` 基于 `isDirectory` / `isFile`，两者都会跟随链接：
 * 工作区里一个 `a -> .` 能让遍历无限递归（`BackupImport.kt` 的注释记过 R-01 那次
 * CI 卡 15 分钟），而一个指向 `filesDir/vault` 的链接会让备份把密钥一起装进去。
 *
 * `Files.walk` 不传 `FOLLOW_LINKS` 就不跟随，但它**仍然会把链接本身当作一个条目**
 * 交出来；这里用 `attrs.isRegularFile` 过滤掉——链接的 attrs 是链接自己的（不跟随），
 * 所以 `isRegularFile` 为假，天然被排除。
 *
 * 交出来的是绝对路径（和 `File.walkTopDown` 一致），调用方自己算相对路径。
 */
internal fun walkFilesNoFollow(root: File): List<File> {
    if (!root.exists()) return emptyList()
    val out = ArrayList<File>()
    // 不传 `FileVisitOption.FOLLOW_LINKS`：这是这一份存在的全部理由。
    Files.walkFileTree(
        root.toPath(),
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) out.add(file.toFile())
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                NLog.w("FileTree", "跳过读不了的条目：$file（${exc.message}）")
                return FileVisitResult.CONTINUE
            }
        },
    )
    return out
}

/**
 * 判断一个路径是不是**真的**普通文件（不跟随链接）。
 *
 * `File.isFile` 会跟随：一个指向 `/data/.../nmoi.db` 的链接也会报 `true`。
 * 判"能不能读它、能不能把它装进备份"时必须问链接自己。
 *
 * `LinkOption.NOFOLLOW_LINKS` **不能省**：`readAttributes` 不传这个参数时默认
 * 跟随链接，于是这个函数会与 `File.isFile` 完全等价、什么都没拦住。
 * 这一条是实测出来的——用 Java 等价复现跑那一组用例时，不传参数的版本
 * "链接不判为普通文件"当场红了。
 */
internal fun isRegularFileNoFollow(file: File): Boolean = runCatching {
    Files.readAttributes(
        file.toPath(),
        BasicFileAttributes::class.java,
        LinkOption.NOFOLLOW_LINKS,
    ).isRegularFile
}.getOrDefault(false)

/**
 * 判断一个路径是不是**真的**目录（不跟随链接）。
 *
 * `File.isDirectory` 同样会跟随，所以"这一段能不能当目录走进去"也要问链接自己。
 */
internal fun isRealDirectory(file: File): Boolean = runCatching {
    // 同上：不传 `NOFOLLOW_LINKS` 就等于 `File.isDirectory`。
    Files.readAttributes(
        file.toPath(),
        BasicFileAttributes::class.java,
        LinkOption.NOFOLLOW_LINKS,
    ).isDirectory
}.getOrDefault(false)

/** 路径本身是不是一条符号链接（不跟随）。 */
internal fun isSymlink(file: File): Boolean = runCatching {
    Files.isSymbolicLink(file.toPath())
}.getOrDefault(false)

/**
 * 从 `root` 往下逐段走，确认 `target` 的**每一级祖先**都真实存在、且都在 `root` 里。
 *
 * 为什么不能只看 `target` 自己：`filesDir/workspace/link -> /data/.../outside` 时，
 * 条目 `workspace/link/sub/file` 的最后一段 `file` 并不存在、`sub` 也不存在，
 * "父目录不存在就放行"会直接放它过去，而 `mkdirs` 会顺着 `link` 在根外建目录。
 *
 * 做法是从 `root` 开始一段一段往下 `lstat`：
 * - 中间任何一段是符号链接 → 拒（不管它指向哪儿，导入不该经由链接写）；
 * - 中间任何一段存在但不是目录 → 拒；
 * - 走完所有存在的段都还在 `root` 里 → 放行（后面缺的段由调用方 `mkdirs` 建）。
 *
 * `relative` 是相对 `root` 的路径，调用方保证它没有 `..`。
 */
internal fun ancestorsStayInside(root: File, relative: String): Boolean {
    val parts = relative.split('/').filter { it.isNotEmpty() && it != "." }
    if (parts.isEmpty()) return false
    var current = root
    // 最后一段是目标自己，由调用方单独判（它可以是"还不存在的文件"）。
    for (part in parts.dropLast(1)) {
        current = File(current, part)
        if (!current.exists() && !isSymlink(current)) continue
        if (isSymlink(current)) return false
        if (!isRealDirectory(current)) return false
    }
    return true
}
