import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** BackupImport.safeToWrite 与 ancestorsStayInside 的等价复现。 */
public class SafeToWriteProbe {

    static boolean isSymlink(File f) { return Files.isSymbolicLink(f.toPath()); }
    static boolean isRealDirectory(File f) {
        try { return Files.readAttributes(f.toPath(), BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS).isDirectory(); } catch (IOException e) { return false; }
    }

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

    static boolean safeToWrite(File root, String relative) {
        if (relative.contains("..")) return false;
        List<String> parts = new ArrayList<>();
        for (String p : relative.split("/")) if (!p.isEmpty()) parts.add(p);
        if (parts.isEmpty()) return false;
        if (!ancestorsStayInside(root, relative)) return false;
        File target = new File(root, relative);
        if (isSymlink(target)) return false;
        File parent = target.getParentFile();
        if (parent == null) return false;
        if (!parent.exists()) return true;
        try {
            String rootReal = root.getCanonicalPath();
            String parentReal = parent.getCanonicalPath();
            return parentReal.equals(rootReal) || parentReal.startsWith(rootReal + File.separator);
        } catch (IOException e) { return false; }
    }

    static int pass = 0, fail = 0;
    static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "  " + detail); }
    }
    static File temp() throws IOException { return Files.createTempDirectory("stw").toFile(); }

    public static void main(String[] args) throws Exception {
        File root = temp();
        new File(root, "workspace").mkdirs();
        new File(root, "vault").mkdirs();
        Files.writeString(new File(root, "vault/keys.bin").toPath(), "密钥");

        File outside = temp();
        Files.writeString(new File(outside, "victim.txt").toPath(), "原始");

        // 1. 正常新文件：放行
        check("正常新文件放行", safeToWrite(root, "workspace/a.txt"), "");

        // 2. 正常多级新目录：放行
        check("正常多级新目录放行", safeToWrite(root, "workspace/x/y/z.txt"), "");

        // 3. 已有文件覆盖：放行
        check("已有文件可覆盖", safeToWrite(root, "vault/keys.bin"), "");

        // 4. 目标本身是链接：拒
        Files.createSymbolicLink(new File(root, "workspace/evil.txt").toPath(),
                new File(root, "vault/keys.bin").toPath());
        check("目标是链接时拒", !safeToWrite(root, "workspace/evil.txt"), "");

        // 5. 祖先链接 + 父目录不存在（审查 1.2 的核心）
        Files.createSymbolicLink(new File(root, "workspace/link").toPath(), outside.toPath());
        check("祖先链接+父目录不存在 被拒（审查 1.2）",
                !safeToWrite(root, "workspace/link/sub/file.txt"), "");

        // 6. 祖先链接 + 父目录存在
        check("祖先链接+父目录存在 被拒",
                !safeToWrite(root, "workspace/link/victim.txt"), "");

        // 7. 经由祖先链接写到根外（真实后果检查）
        boolean allowed = safeToWrite(root, "workspace/link/newdir/deep.txt");
        if (allowed) {
            File t = new File(root, "workspace/link/newdir/deep.txt");
            t.getParentFile().mkdirs();
            Files.writeString(t.toPath(), "写进来了");
        }
        check("根外没有被建出 newdir", !new File(outside, "newdir").exists(), "");
        check("根外 victim 未变",
                Files.readString(new File(outside, "victim.txt").toPath()).equals("原始"), "");

        // 8. `..` 直接拒
        check("`..` 被拒", !safeToWrite(root, "../outside.txt"), "");
        check("中间 `..` 被拒", !safeToWrite(root, "workspace/../../x.txt"), "");

        // 9. 中间段是普通文件
        Files.writeString(new File(root, "workspace/afile").toPath(), "x");
        check("中间段是文件时拒", !safeToWrite(root, "workspace/afile/deep.txt"), "");

        // 10. 空路径
        check("空路径拒", !safeToWrite(root, ""), "");
        check("只有斜杠拒", !safeToWrite(root, "///"), "");

        System.out.println("\n" + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
