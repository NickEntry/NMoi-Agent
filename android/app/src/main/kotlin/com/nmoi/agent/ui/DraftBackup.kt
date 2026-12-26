package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 草稿进备份的形状（D596）。
 *
 * 界面上的说法是「输入框里没发出去的字（不含待发附件）」。所以备份里只带文字，
 * 不带 `draft-<bucket>.json` 里那几 MB base64 附件。
 *
 * 文字有两个来源：`DraftStore` 的 SharedPreferences，以及 `draft-<bucket>.json`
 * 的 `text` 字段（老格式 `new-draft.json` 同）。导出时合成一份 `drafts.json`，
 * 导入时写回 `DraftStore`——两条读写路径收在这一处，清单那边只认这一个文件名。
 */
internal object DraftBackup {

    /** 备份里那份草稿文件的名字。 */
    const val FILE = "drafts.json"

    /** 旧版只有这一份新会话草稿。 */
    private const val LEGACY = "new-draft.json"

    private const val FORMAT = 1

    /** 这个包内路径是不是草稿（当前格式或旧格式）。 */
    fun isDraftFile(rel: String): Boolean =
        rel == FILE || rel == LEGACY || (rel.startsWith("draft-") && rel.endsWith(".json"))

    /** 把当前所有草稿文字写成一份 `drafts.json` 到 [stage]。返回写了几条。 */
    fun export(context: Context, stage: File): Int {
        val texts = JSONObject()
        // 先收 prefs 里那一份（每个会话 + 新会话位）。
        for ((key, text) in DraftStore.all(context)) {
            if (text.isNotBlank()) texts.put(key, text)
        }
        // 再收文件里带的文字（老数据或还没写进 prefs 的那份）。
        val files = context.filesDir.listFiles() ?: emptyArray()
        for (file in files) {
            val name = file.name
            if (name != LEGACY && !(name.startsWith("draft-") && name.endsWith(".json"))) continue
            if (!file.isFile) continue
            val bucket = if (name == LEGACY) NewChatDraft.NEW else name.removePrefix("draft-").removeSuffix(".json")
            if (texts.has(bucket)) continue
            val text = runCatching { JSONObject(file.readText()).optString("text", "") }.getOrDefault("")
            if (text.isNotBlank()) texts.put(bucket, text)
        }
        if (texts.length() == 0) return 0
        val root = JSONObject().put("format", FORMAT).put("texts", texts)
        File(stage, FILE).writeText(root.toString())
        return texts.length()
    }

    /** 把一份草稿文件里的文字写回 `DraftStore`。返回写了几条。 */
    fun applyFile(context: Context, rel: String, file: File): Int {
        val bucket = when {
            rel == FILE -> null
            rel == LEGACY -> NewChatDraft.NEW
            rel.startsWith("draft-") && rel.endsWith(".json") ->
                rel.removePrefix("draft-").removeSuffix(".json")
            else -> return 0
        }
        val root = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return 0
        if (bucket == null) {
            val texts = root.optJSONObject("texts") ?: return 0
            var applied = 0
            for (key in texts.keys()) {
                val text = texts.optString(key, "")
                if (text.isNotBlank()) {
                    DraftStore.save(context, key, text)
                    applied += 1
                }
            }
            return applied
        }
        val text = root.optString("text", "")
        if (text.isBlank()) return 0
        DraftStore.save(context, bucket, text)
        return 1
    }

    /** 覆盖模式清草稿：清掉文字（prefs 与草稿文件里的 `text`），附件字节不动。返回清掉的条数。 */
    fun clear(context: Context): Int {
        val all = DraftStore.all(context)
        for (key in all.keys) DraftStore.save(context, key, "")
        var removed = all.size
        val files = context.filesDir.listFiles() ?: emptyArray()
        for (file in files) {
            val name = file.name
            if (name != LEGACY && !(name.startsWith("draft-") && name.endsWith(".json"))) continue
            if (!file.isFile) continue
            val root = runCatching { JSONObject(file.readText()) }.getOrNull() ?: continue
            if (root.optString("text", "").isBlank()) continue
            val images = root.optJSONArray("images")
            val pending = root.optJSONArray("files")
            if ((images == null || images.length() == 0) && (pending == null || pending.length() == 0)) {
                if (file.delete()) removed += 1
                continue
            }
            root.put("text", "")
            runCatching { file.writeText(root.toString()) }
            removed += 1
        }
        return removed
    }
}
