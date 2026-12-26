package com.nmoi.agent.ui

import android.content.Context
import java.io.File
import java.io.Reader

/**
 * 「本地凭据」那一档要信任的根证书（D611）。
 *
 * 只有一份文件：`filesDir/proxy-ca.pem`，里面是用户导入的 PEM（可以有好几张）。
 * 语义就一句：**这一档只信这份文件里的证书**——不读系统根、不走平台 TrustManager，
 * 所以界面上写的和请求时验的是同一件事。
 *
 * 为什么是"整份替换"不是"追加"：PEM 里本来就能放好几张，追加之后"删掉其中一张"
 * 就无从下手了；要换一家根，重新导一份。
 */
internal object ProxyCa {
    private const val FILE_NAME = "proxy-ca.pem"
    private const val BEGIN = "-----BEGIN CERTIFICATE-----"

    /** 512 KB：一张证书 1–2 KB，够放一整串中间证书，又不至于让界面卡住。 */
    private const val MAX_CHARS = 512 * 1024

    /** 这份文本里有几张证书（按 `BEGIN CERTIFICATE` 数，不做 DER 解析——那是原生层的事）。 */
    fun count(pem: String?): Int {
        if (pem.isNullOrEmpty()) return 0
        var total = 0
        var index = pem.indexOf(BEGIN)
        while (index >= 0) {
            total += 1
            index = pem.indexOf(BEGIN, index + BEGIN.length)
        }
        return total
    }

    /** 这份文本能不能当证书用；能就返回 `null`，不能就返回一句人话。 */
    fun problem(text: String): String? = when {
        text.isBlank() -> "这个文件是空的"
        text.length > MAX_CHARS -> "文件太大（超过 512 KB）——这里要的是证书，不是整份证书包"
        count(text) == 0 -> "文件里没有 CERTIFICATE 块（要 PEM 格式的证书，不是 DER / P7B）"
        else -> null
    }

    /** 读的时候就把上限卡住：多读一个字符就能判"太大"，不用先把几百兆读进内存。 */
    fun readCapped(reader: Reader): String {
        val out = StringBuilder()
        val chunk = CharArray(8192)
        reader.use {
            while (out.length <= MAX_CHARS) {
                val read = it.read(chunk)
                if (read < 0) break
                out.append(chunk, 0, read)
            }
        }
        return out.toString()
    }

    fun load(context: Context): String = loadFrom(context.filesDir)

    /** 与 [load] 同一件事，根目录由调用方给（单测用临时目录）。 */
    fun loadFrom(root: File): String {
        val file = File(root, FILE_NAME)
        if (!file.isFile || file.length() > MAX_CHARS) return ""
        return runCatching { file.readText() }.getOrDefault("")
    }

    /** 导入一份 PEM：整份替换，返回里面有几张证书。 */
    fun save(context: Context, text: String): Result<Int> = saveTo(context.filesDir, text)

    /** 与 [save] 同一件事，根目录由调用方给（单测用临时目录）。 */
    fun saveTo(root: File, text: String): Result<Int> = runCatching {
        problem(text)?.let { throw IllegalArgumentException(it) }
        val target = File(root, FILE_NAME)
        val temp = File(root, "$FILE_NAME.part")
        temp.writeText(text)
        if (!temp.renameTo(target)) {
            temp.delete()
            throw IllegalStateException("写不进 ${target.name}")
        }
        count(text)
    }

    fun clear(context: Context) = clearIn(context.filesDir)

    /** 与 [clear] 同一件事，根目录由调用方给（单测用临时目录）。 */
    fun clearIn(root: File) {
        File(root, FILE_NAME).delete()
    }
}
