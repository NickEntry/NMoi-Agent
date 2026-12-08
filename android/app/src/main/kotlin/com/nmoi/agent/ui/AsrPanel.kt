package com.nmoi.agent.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * 「语音转写」这一层（D523 / D528）：配一套 OpenAI 兼容的转写端点。
 *
 * # 它不讲 whisper
 *
 * 底下是 `POST {base_url}/audio/transcriptions`——OpenAI、Groq、DeepInfra、Fireworks、
 * SiliconFlow、LM Studio、本机 `faster-whisper-server` 都照着它实现。所以这里只有
 * 地址 / 模型 / 语言 / key 四样，不出现「下载模型」四个字（那是另一条路，`modality.md` §10）。
 *
 * # 与「听觉覆盖」的关系
 *
 * 配好之后，发音频时**先走这里**（几秒回一段文字，便宜）；没配才退回让多模态模型自己听
 * （只有少数模型吃、按 token 计费、长音频很贵）。两条都配了也走这里。
 */
@Composable
internal fun AsrPanel(
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val saved = remember { AsrRepository.load(context) }
    var hasKey by remember { mutableStateOf(AsrRepository.key(context).isNotBlank()) }
    var baseUrl by remember { mutableStateOf(saved?.baseUrl.orEmpty()) }
    var model by remember { mutableStateOf(saved?.model.orEmpty()) }
    var language by remember { mutableStateOf(saved?.language.orEmpty()) }
    var prompt by remember { mutableStateOf(saved?.prompt.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var reveal by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    fun current(): AsrSettings = (saved ?: AsrSettings()).copy(
        baseUrl = baseUrl.trim(),
        model = model.trim(),
        language = language.trim(),
        prompt = prompt,
    )

    /** 存下来（key 一起）。地址与模型名的毛病先拦一道，别把一份用不了的东西写进去。 */
    fun persist(): Result<AsrSettings> {
        AsrRepository.urlProblem(baseUrl)?.let { return Result.failure(IllegalStateException(it)) }
        AsrRepository.modelProblem(model)?.let { return Result.failure(IllegalStateException(it)) }
        if (key.isNotBlank()) {
            AsrRepository.saveKey(context, key).onFailure {
                return Result.failure(IllegalStateException("key 没存进 vault：${it.message}"))
            }
            hasKey = true
        }
        val settings = current()
        AsrRepository.save(context, settings)
        onChanged()
        return Result.success(settings)
    }

    /**
     * 测一下：发一段 0.2 秒的静音 wav。
     *
     * 为什么不发用户手上的录音：这一层可能是在没录音的时候打开的，而"端点通不通"与
     * "这段录音能不能转"是两件事——先把前者验掉。静音 wav 对面照样会回一个空字符串，
     * 那也算通（HTTP 200 就够）。
     */
    fun test() {
        if (busy) return
        busy = true
        notice = "正在连转写端点…"
        val prepared = persist()
        val settings = prepared.getOrElse {
            busy = false
            notice = it.message
            return
        }
        scope.launch {
            val request = AsrRepository.requestOf(
                settings = settings,
                key = AsrRepository.key(context),
                fileName = "probe.wav",
                mime = "audio/wav",
                bytes = silenceWav(),
            )
            if (request == null) {
                busy = false
                notice = "地址或模型还没填全"
                return@launch
            }
            val started = System.currentTimeMillis()
            val result = AsrClient.transcribe(request)
            val elapsed = System.currentTimeMillis() - started
            busy = false
            result.fold(
                onSuccess = { text ->
                    AsrRepository.save(
                        context,
                        settings.copy(lastOkAt = System.currentTimeMillis(), lastError = ""),
                    )
                    onChanged()
                    notice = "通了（${elapsed} ms）：${AsrRepository.endpointOf(settings.baseUrl)}\n" +
                        "静音样本回的是「${text.take(60).ifBlank { "(空)" }}」——这是正常的。"
                },
                onFailure = { failure ->
                    AsrRepository.save(
                        context,
                        settings.copy(lastError = failure.message.orEmpty().take(300)),
                    )
                    onChanged()
                    notice = "没通：${failure.message.orEmpty().ifBlank { "原因没记下来" }}"
                },
            )
        }
    }

    OverlayCardBox(onDismiss = onDismiss) {
        Text(
            text = "语音转写",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "一套 OpenAI 兼容的 /audio/transcriptions：OpenAI、Groq、SiliconFlow、" +
                "本机 faster-whisper-server 都照着它实现。配好之后发音频会先转成文字，" +
                "比让模型整段听便宜得多。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 430.dp)
                .verticalScroll(rememberScrollState())
                .padding(top = 10.dp),
        ) {
            Label("地址（到 /v1 就行，也可以直接粘整条端点）")
            Field(value = baseUrl, onValue = { baseUrl = it })
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AsrPresets.all.forEach { preset ->
                    AsrChip(
                        label = preset.name,
                        selected = baseUrl.trim().trimEnd('/') == preset.baseUrl,
                        onClick = {
                            baseUrl = preset.baseUrl
                            if (model.isBlank()) model = preset.model
                            notice = null
                        },
                    )
                }
            }

            Label("模型")
            Field(value = model, onValue = { model = it })

            Label("语言（ISO-639-1，留空让它自己判）")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("" to "自动", "zh" to "中文", "en" to "英文", "ja" to "日文").forEach { (code, label) ->
                    AsrChip(
                        label = label,
                        selected = language == code,
                        onClick = { language = code },
                    )
                }
            }

            Label("提示词（可选：专有名词、人名，帮它认对）")
            Field(value = prompt, onValue = { prompt = it })

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "key" + if (hasKey && key.isBlank()) " · 已经存过，不填就沿用" else "（本机服务可以留空）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (reveal) "隐藏" else "显示",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable { reveal = !reveal }
                        .padding(start = 8.dp, top = 2.dp, bottom = 2.dp, end = 2.dp),
                )
            }
            Field(value = key, onValue = { key = it }, masked = !reveal)

            val savedLine = saved?.let { previous ->
                when {
                    previous.lastError.isNotBlank() -> "上次没通：${previous.lastError}"
                    previous.lastOkAt > 0L -> "上次通了"
                    else -> "还没测过"
                }
            }
            val line = notice ?: savedLine
            if (line != null) {
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        notice == null -> MaterialTheme.colorScheme.onSurfaceVariant
                        notice!!.startsWith("通了") -> MaterialTheme.colorScheme.primary
                        notice!!.startsWith("正在") -> MaterialTheme.colorScheme.onSurfaceVariant
                        else -> MaterialTheme.colorScheme.error
                    },
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (saved != null) {
                Text(
                    text = "清掉",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .clickable {
                            AsrRepository.clear(context)
                            onChanged()
                            onDismiss()
                        }
                        .padding(vertical = 6.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            DialogPill(label = "关闭", onClick = onDismiss)
            Spacer(Modifier.width(8.dp))
            DialogPill(
                label = if (busy) "测着呢…" else "测一下",
                primary = true,
                enabled = !busy,
                onClick = { test() },
            )
        }
    }
}

/** 常见端点。**只是省打字**：地址与模型都能改，改了就以用户填的为准。 */
internal class AsrPreset(val name: String, val baseUrl: String, val model: String)

internal object AsrPresets {
    val all = listOf(
        AsrPreset("OpenAI", "https://api.openai.com/v1", "whisper-1"),
        AsrPreset("Groq", "https://api.groq.com/openai/v1", "whisper-large-v3"),
        AsrPreset("SiliconFlow", "https://api.siliconflow.cn/v1", "FunAudioLLM/SenseVoiceSmall"),
        AsrPreset("本机 whisper", "http://127.0.0.1:8000/v1", "whisper-1"),
    )
}

@Composable
private fun Label(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 12.dp),
    )
}

@Composable
private fun AsrChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun Field(
    value: String,
    onValue: (String) -> Unit,
    masked: Boolean = false,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    ) {
        Box(modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp)) {
            BasicTextField(
                value = value,
                onValueChange = onValue,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                visualTransformation = if (masked) {
                    PasswordVisualTransformation()
                } else {
                    VisualTransformation.None
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * 一段 0.2 秒的静音 16-bit PCM WAV（24 kHz 单声道）。
 *
 * 手写而不是塞一个资源文件：这 9 648 字节的头部只有十几行，而多一个 asset 就多一条
 * 打包时要核的东西。对面收到它会回一个空字符串——**通了**就是这个意思。
 */
internal fun silenceWav(): ByteArray {
    val sampleRate = 24_000
    val samples = sampleRate / 5
    val dataBytes = samples * 2
    val out = java.io.ByteArrayOutputStream(44 + dataBytes)
    fun u32(value: Int) {
        out.write(value and 0xff)
        out.write((value shr 8) and 0xff)
        out.write((value shr 16) and 0xff)
        out.write((value shr 24) and 0xff)
    }
    fun u16(value: Int) {
        out.write(value and 0xff)
        out.write((value shr 8) and 0xff)
    }
    out.write("RIFF".toByteArray())
    u32(36 + dataBytes)
    out.write("WAVE".toByteArray())
    out.write("fmt ".toByteArray())
    u32(16)
    u16(1) // PCM
    u16(1) // 单声道
    u32(sampleRate)
    u32(sampleRate * 2) // 字节率
    u16(2) // 块对齐
    u16(16) // 位深
    out.write("data".toByteArray())
    u32(dataBytes)
    repeat(dataBytes) { out.write(0) }
    return out.toByteArray()
}

/** 语音那一格旁边的一句话。`null` = 还没配。 */
internal fun asrSummary(context: Context): String? {
    val settings = AsrRepository.load(context) ?: return null
    if (!AsrRepository.configured(context)) return null
    return settings.model
}

/** 小圆点：配好了是主色，没配是灰的。 */
@Composable
internal fun AsrDot(ready: Boolean) {
    Box(
        modifier = Modifier
            .size(6.dp)
            .background(
                if (ready) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                },
                CircleShape,
            ),
    )
}