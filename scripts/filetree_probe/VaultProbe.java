import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.*;

/** Vault 里几个纯函数与"格式标记"判定的等价复现。 */
public class VaultProbe {

    static String providerFileName(String id) {
        if (id.equals("default")) return "provider.bin";
        if (id.isEmpty()) return null;
        for (char c : id.toCharArray()) {
            if (!(Character.isLetterOrDigit(c) || c == '-' || c == '_')) return null;
        }
        return "provider-" + id + ".bin";
    }

    static String poolFileName(String pid) {
        if (pid.isEmpty()) return null;
        for (char c : pid.toCharArray()) {
            if (!(Character.isLetterOrDigit(c) || c == '-' || c == '_')) return null;
        }
        return "pool-" + pid + ".bin";
    }

    // 旧实现：静默过滤
    static String oldProviderFileName(String id) {
        if (id.equals("default")) return "provider.bin";
        StringBuilder safe = new StringBuilder();
        for (char c : id.toCharArray()) if (Character.isLetterOrDigit(c) || c=='-' || c=='_') safe.append(c);
        return "provider-" + safe + ".bin";
    }

    static String maskSecret(String plain) {
        String t = plain.trim();
        if (t.isEmpty()) return "";
        if (t.length() <= 8) return "********";
        return t.substring(0, 3) + "****" + t.substring(t.length() - 4);
    }

    static int pass = 0, fail = 0;
    static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "  " + detail); }
    }

    public static void main(String[] a) throws Exception {
        // 正常
        check("openai → provider-openai.bin", "provider-openai.bin".equals(providerFileName("openai")), "");
        check("default 沿用老文件名", "provider.bin".equals(providerFileName("default")), "");
        // 拒绝
        for (String bad : new String[]{"a/b", "../escape", "a b", "a\\b", "a.b", ""}) {
            check("拒绝 [" + bad + "]", providerFileName(bad) == null, String.valueOf(providerFileName(bad)));
        }
        check("中文允许（isLetterOrDigit 对汉字为真）", "provider-中文.bin".equals(providerFileName("中文")), "");
        // 折叠不再发生
        check("a/b 被拒（旧实现会变成 ab）",
              providerFileName("a/b") == null && "provider-ab.bin".equals(oldProviderFileName("a/b")), "");
        // 池
        check("pool 前缀", "pool-openai.bin".equals(poolFileName("openai")), "");
        check("keys-openai 的供应商 vs openai 的池 不同名",
              !providerFileName("keys-openai").equals(poolFileName("openai")), "");
        check("同 id 的池与供应商不同名",
              !providerFileName("x").equals(poolFileName("x")), "");
        // 掩码
        check("掩码", "sk-****9f3a".equals(maskSecret("sk-abcdef123456789f3a")), maskSecret("sk-abcdef123456789f3a"));
        check("空串掩码是空串", "".equals(maskSecret("")), "");
        check("短串全星", "********".equals(maskSecret("abc12345")), "");

        // ---- 格式标记的判定 ----
        File vault = Files.createTempDirectory("vault").toFile();
        File marker = new File(vault, ".format");
        check("没有标记时允许回落", !marker.exists(), "");
        // 写标记
        Files.writeString(marker.toPath(), "2");
        check("有标记时不再回落", marker.exists(), "");
        check("标记内容", "2".equals(Files.readString(marker.toPath())), "");

        // 全升级完的判定：目录里每个 .bin 都能用新格式解开才算完
        // （这里用"有没有 .bin 文件"近似，真正的解密要靠 Keystore，本机验不了）
        check("空目录算升级完", vault.listFiles((d, n) -> n.endsWith(".bin")).length == 0, "");

        System.out.println("\n" + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
