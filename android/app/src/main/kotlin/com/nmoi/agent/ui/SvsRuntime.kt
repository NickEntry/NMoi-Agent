package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 唱歌引擎运行时（D637）。
 *
 * 判据落在 `voice/svs/runtime.json`：`ToolingRepository.svsEngine`、
 * `VoiceRepository.singStatus` 都认它。这里负责**真的把它写出来**——
 * 选中了声库、`libonnxruntime.so` 在、`ort` 加载成功，三样齐了才写；缺一样就删掉。
 *
 * 为什么不在 core 里写：运行时是 APK 里的 `.so`，路径只有平台侧知道；
 * core 只认 `OrtRunner::init(path)` 这个入口。
 */
internal object SvsRuntime {
    private const val ORT_VERSION = "1.20.0"

    private fun runtimeFile(context: Context): File =
        File(File(File(context.filesDir, "voice"), "svs"), "runtime.json")

    /** 重新判一遍并写/删 `runtime.json`。返回现在能不能唱。 */
    fun refresh(context: Context): Boolean {
        val runtime = runtimeFile(context)
        val selected = VoiceBankRepository.selected(context)
        val bank = VoiceBankRepository.installed(context).firstOrNull { it.id == selected }
        if (bank == null || !File(bank.dir, "dsconfig.yaml").isFile) {
            runtime.delete()
            return false
        }
        val library = File(context.applicationInfo.nativeLibraryDir, "libonnxruntime.so")
        if (!library.isFile) {
            runtime.delete()
            return false
        }
        val loaded = runCatching {
            val result = JSONObject(NativeBridge.svsInitJson(library.absolutePath))
            result.optBoolean("ok")
        }.getOrDefault(false)
        if (!loaded) {
            runtime.delete()
            return false
        }
        runtime.parentFile?.mkdirs()
        val body = JSONObject()
            .put("engine", "diffsinger-onnx")
            .put("ort", ORT_VERSION)
            .put("bank", bank.name)
            .toString()
        if (runtime.isFile && runCatching { runtime.readText() }.getOrNull() == body) return true
        val temp = File(runtime.parentFile, "runtime.json.part")
        runCatching {
            temp.writeText(body)
            if (!temp.renameTo(runtime)) {
                runtime.writeText(body)
                temp.delete()
            }
        }.onFailure {
            runtime.delete()
            return false
        }
        return runtime.isFile
    }

    /** 现在能不能唱（不重新初始化，只看 `runtime.json` 与选中的声库）。 */
    fun ready(context: Context): Boolean {
        if (!runtimeFile(context).isFile) return false
        val selected = VoiceBankRepository.selected(context)
        return VoiceBankRepository.installed(context).any { it.id == selected }
    }
}
