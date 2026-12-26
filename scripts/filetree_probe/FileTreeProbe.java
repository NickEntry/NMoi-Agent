import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** FileTree.kt 里那几个函数的逐条等价复现，用来在本机验证逻辑。 */
public class FileTreeProbe {

    static void deleteTreeNoFollow(File root) throws IOException {
        if (!root.exists()) return;
        Files.walkFileTree(root.toPath(), new SimpleFileVisitor<Path>() {
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file); return FileVisitResult.CONTINUE;
            }
            public FileVisitResult visitFileFailed(Path file, IOException exc) { return FileVisitResult.CONTINUE; }
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.deleteIfExists(dir); return FileVisitResult.CONTINUE;
            }
        });
    }

    static List<File> walkFilesNoFollow(File root) throws IOException {
        List<File> out = new ArrayList<>();
        if (!root.exists()) return out;
        Files.walkFileTree(root.toPath(), new SimpleFileVisitor<Path>() {
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile()) out.add(file.toFile());
                return FileVisitResult.CONTINUE;
            }
            public FileVisitResult visitFileFailed(Path file, IOException exc) { return FileVisitResult.CONTINUE; }
        });
        return out;
    }

    static boolean isRegularFileNoFollow(File f) {
        try {
            return Files.readAttributes(f.toPath(), BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS).isRegularFile();
        }
        catch (IOException e) { return false; }
    }

    static boolean isRealDirectory(File f) {
        try {
            return Files.readAttributes(f.toPath(), BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS).isDirectory();
        }
        catch (IOException e) { return false; }
    }

    static boolean isSymlink(File f) { return Files.isSymbolicLink(f.toPath()); }

    static boolean ancestorsStayInside(File root, String relative) {
        List<String> parts = new ArrayList<>();
        for (String p : relative.split("/")) if (!p.isEmpty() && !p.equals(".")) parts.add(p);
        if (parts.isEmpty()) return false;
        File current = root;
        for (int i = 0; i < parts.size() - 1; i++) {
            current = new File(current, parts.get(i));
            if (!current.exists() && !isSymlink(current)) continue;
            if (isSymlink(current)) return false;
            if (!isRealDirectory(current)) return false;
        }
        return true;
    }

    // ---------------- 断言 ----------------
    static int pass = 0, fail = 0;
    static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "  " + detail); }
    }
    static File temp() throws IOException { return Files.createTempDirectory("probe").toFile(); }
    static File bait() throws IOException {
        File o = temp();
        Files.writeString(new File(o, "secret.txt").toPath(), "秘密");
        new File(o, "deep").mkdirs();
        Files.writeString(new File(o, "deep/inside.txt").toPath(), "更深");
        return o;
    }

    public static void main(String[] args) throws Exception {
        // 1. 遍历不跟目录链接
        File root = temp();
        Files.writeString(new File(root, "real.txt").toPath(), "a");
        File outside = bait();
        Files.createSymbolicLink(new File(root, "loop").toPath(), root.toPath());
        Files.createSymbolicLink(new File(root, "out").toPath(), outside.toPath());
        Set<String> found = new TreeSet<>();
        for (File f : walkFilesNoFollow(root)) found.add(f.getName());
        check("遍历不跟目录链接（含 a -> .）", found.equals(Set.of("real.txt")), found.toString());

        // 2. 遍历不跟文件链接
        File root2 = temp();
        File outside2 = bait();
        Files.createSymbolicLink(new File(root2, "link.txt").toPath(), new File(outside2, "secret.txt").toPath());
        check("遍历不跟文件链接", walkFilesNoFollow(root2).isEmpty(), "");
        check("但链接能被认出来", isSymlink(new File(root2, "link.txt")), "");

        // 3. 判普通文件
        File root3 = temp();
        File outside3 = bait();
        File real = new File(root3, "real.txt"); Files.writeString(real.toPath(), "x");
        File link = new File(root3, "link.txt");
        Files.createSymbolicLink(link.toPath(), new File(outside3, "secret.txt").toPath());
        check("真文件判为普通文件", isRegularFileNoFollow(real), "");
        check("链接不判为普通文件", !isRegularFileNoFollow(link), "");
        check("对照：File.isFile 会跟随（所以必须换掉）", link.isFile(), "");

        // 4. 判目录
        File root4 = temp();
        File outside4 = bait();
        File realDir = new File(root4, "sub"); realDir.mkdirs();
        File linkDir = new File(root4, "link");
        Files.createSymbolicLink(linkDir.toPath(), outside4.toPath());
        check("真目录判为目录", isRealDirectory(realDir), "");
        check("链接不判为目录", !isRealDirectory(linkDir), "");
        check("对照：File.isDirectory 会跟随", linkDir.isDirectory(), "");

        // 5. 删除不删链接目标
        File root5 = temp();
        File outside5 = bait();
        File target = new File(root5, "sessions"); target.mkdirs();
        new File(target, "tmp").mkdirs();
        Files.writeString(new File(target, "tmp/mine.txt").toPath(), "我的");
        Files.createSymbolicLink(new File(target, "tmp/out").toPath(), outside5.toPath());
        deleteTreeNoFollow(target);
        check("整棵树删掉了", !target.exists(), "");
        check("链接目标还在：secret.txt",
              Files.readString(new File(outside5, "secret.txt").toPath()).equals("秘密"), "");
        check("链接目标还在：deep/inside.txt",
              Files.readString(new File(outside5, "deep/inside.txt").toPath()).equals("更深"), "");

        // 6. 祖先检查
        File root6 = temp();
        File outside6 = bait();
        new File(root6, "workspace").mkdirs();
        Files.createSymbolicLink(new File(root6, "workspace/link").toPath(), outside6.toPath());
        check("正常路径放行", ancestorsStayInside(root6, "workspace/a/b.txt"), "");
        check("经由链接的路径被拒（审查 1.2）",
              !ancestorsStayInside(root6, "workspace/link/sub/file"), "");
        check("经由链接指向已有文件也被拒",
              !ancestorsStayInside(root6, "workspace/link/secret.txt"), "");

        // 7. 中间段是文件
        File root7 = temp();
        new File(root7, "workspace").mkdirs();
        Files.writeString(new File(root7, "workspace/afile").toPath(), "x");
        check("中间段是文件时被拒", !ancestorsStayInside(root7, "workspace/afile/deep.txt"), "");

        // 8. 缺失的中间段放行
        check("缺失的中间段放行", ancestorsStayInside(root7, "a/b/c/file.txt"), "");

        // 9. 正常树与旧实现一致
        File root9 = temp();
        new File(root9, "a/b").mkdirs();
        Files.writeString(new File(root9, "a/one.txt").toPath(), "1");
        Files.writeString(new File(root9, "a/b/two.txt").toPath(), "2");
        Files.writeString(new File(root9, "top.txt").toPath(), "3");
        List<String> ours = new ArrayList<>();
        for (File f : walkFilesNoFollow(root9)) ours.add(f.getName());
        Collections.sort(ours);
        check("正常树结果与旧实现一致", ours.equals(List.of("one.txt", "top.txt", "two.txt")), ours.toString());

        System.out.println("\n" + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
