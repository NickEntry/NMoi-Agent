# FileTree 判据的等价复现（Java）

## 为什么这里有一份 Java

Kotlin 编译与单测一律交 CI（本机没有 kotlinc，D554 记过）。而 `FileTree.kt` 里那几个函数
是**纯 java.nio 逻辑**——它们的行为在 JVM 上和 Kotlin 里一模一样。

所以本机验证的办法是：用 Java 把同一段逻辑逐条写一遍，跑真文件系统。
这样"逻辑对不对"当场就知道，不用等 2–3 分钟一轮的 `android-check`；
CI 那一边仍然跑 Kotlin 单测（`FileTreeNoFollowTest.kt`），两边判据一致。

**这不是替代品，是并行的一份**：改了 `FileTree.kt` 的判据，这里要同步改；
两边结论不一致时，以真机/CI 为准，并回来修这一份。

## 跑法

```bash
cd scripts/filetree_probe
javac -d /tmp/ftprobe FileTreeProbe.java SafeToWriteProbe.java VaultProbe.java && \
  java -cp /tmp/ftprobe FileTreeProbe && \
  java -cp /tmp/ftprobe SafeToWriteProbe && \
  java -cp /tmp/ftprobe VaultProbe
rm -rf /tmp/ftprobe
```

两条都打印 `N passed, 0 failed` 才算过（退出码 0）。

## 它验到了什么（每一条都对应审查里的一个绕过）

| 用例 | 对应 |
|---|---|
| 遍历不跟目录链接（含 `a -> .`） | R-01 那次 CI 卡 15 分钟的同一种输入 |
| 遍历不跟文件链接 | 导出会把链接目标装进包里（审查 1.1） |
| 判普通文件/目录时不跟随链接 | 这条**先红过**：`Files.readAttributes` 不传 `NOFOLLOW_LINKS` 时默认跟随 |
| 删除整棵树不删链接目标 | `deleteRecursively` 删到根外（审查 1.3） |
| 祖先检查拦住经由链接的路径 | 审查 1.2 的核心：`workspace/link/sub/file` |
| 祖先检查对缺失的中间段放行 | 反过来：一律拒绝会让"导入一份新备份"整个做不了 |
| 正常树结果与旧实现一致 | 防链接不能顺手改坏正常路径 |
| `safeToWrite` 的 13 条 | 审查 1.2 那个绕过的完整边界（含 `..`、空路径、中间段是文件） |
| `VaultProbe` 的 20 条 | 审查第 5 条：文件名拒绝而非折叠、pool 与 provider 命名空间分开、格式标记的开关 |

## 旧实现真的能被绕过（记在这里，别只留一句"已修"）

`OldSafeToWrite.java`（当时在 `/tmp` 里跑的，没留）复现的是 D567 那一版：
`父目录不存在 → return true`。喂 `workspace/link -> outside` 与条目
`workspace/link/sub/file.txt`，结果是：

```text
旧实现放行了吗：true
根外被建出 sub 目录：true
根外 sub/file.txt 内容：写进来了
```

也就是说：**那份"已修"的记录是错的**，导出侧与这条祖先绕过当时都还开着。
新实现把这三行全部变成"拒 / 没建 / 没写"。
