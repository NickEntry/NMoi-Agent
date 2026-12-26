package com.nmoi.agent.ui.Terminal

import android.util.Base64
import com.nmoi.agent.ui.NativeBridge
import org.json.JSONObject

/** 一次增量读的结果。 */
internal class PtyRead(
    val data: ByteArray,
    /** **下一次从哪儿读**。必须用这个数，不许自己加——丢字节时真实起点会跳。 */
    val next: Long,
    /** 中间有一段没了（缓冲超上限）。界面必须整屏重画，不能接着画。 */
    val dropped: Boolean,
    /** 子进程走了。走了之后还能把剩下的读一次。 */
    val closed: Boolean,
)

/**
 * 持久终端的 Kotlin 一侧（D478）。
 *
 * 六个动词一一对上 `crates/ffi/src/pty.rs`，中间只做 base64 与 JSON。
 * 语义全在 Rust 那边（`crates/core/src/pty.rs`）：这里不判断"能不能开"，
 * 只把失败原样带出来——那句失败里写着程序名与 PATH，是给用户看的。
 */
internal object PtyBridge {

    fun open(
        id: String,
        cwd: String,
        program: List<String>,
        env: Map<String, String>,
        cols: Int,
        rows: Int,
        /** 要从继承来的环境里摘掉的变量名（D502）：系统 shell 要摘 `LD_PRELOAD` 那几个。 */
        envRemove: List<String> = emptyList(),
    ): Result<PtyOpened> = runCatching {
        val spec = JSONObject()
            .put("id", id)
            .put(
                "spec",
                JSONObject()
                    .put("cwd", cwd)
                    .put("argv", org.json.JSONArray(program))
                    .put("env", JSONObject(env.toMap()))
                    .put("env_remove", org.json.JSONArray(envRemove))
                    .put("cols", cols)
                    .put("rows", rows),
            )
            .toString()
        val envelope = JSONObject(NativeBridge.ptyOpenJson(spec))
        require(envelope.optBoolean("ok", false)) { errorText(envelope) }
        PtyOpened(
            pid = envelope.optLong("pid", 0L),
            cols = envelope.optInt("cols", cols),
            rows = envelope.optInt("rows", rows),
        )
    }

    fun read(id: String, since: Long): Result<PtyRead> = runCatching {
        val envelope = JSONObject(
            NativeBridge.ptyReadJson(JSONObject().put("id", id).put("since", since).toString()),
        )
        require(envelope.optBoolean("ok", false)) { errorText(envelope) }
        val raw = envelope.optString("data", "")
        PtyRead(
            data = if (raw.isEmpty()) ByteArray(0) else Base64.decode(raw, Base64.DEFAULT),
            next = envelope.optLong("next", since),
            dropped = envelope.optBoolean("dropped", false),
            closed = envelope.optBoolean("closed", false),
        )
    }

    fun write(id: String, bytes: ByteArray): Result<Int> = runCatching {
        val envelope = JSONObject(
            NativeBridge.ptyWriteJson(
                JSONObject()
                    .put("id", id)
                    .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                    .toString(),
            ),
        )
        require(envelope.optBoolean("ok", false)) { errorText(envelope) }
        envelope.optInt("written", 0)
    }

    fun resize(id: String, cols: Int, rows: Int): Result<Unit> = runCatching {
        val envelope = JSONObject(
            NativeBridge.ptyResizeJson(
                JSONObject().put("id", id).put("cols", cols).put("rows", rows).toString(),
            ),
        )
        require(envelope.optBoolean("ok", false)) { errorText(envelope) }
        Unit
    }

    fun close(id: String) {
        runCatching {
            NativeBridge.ptyCloseJson(JSONObject().put("id", id).toString())
        }
    }

    fun alive(id: String): Boolean = runCatching {
        val envelope = JSONObject(NativeBridge.ptyAliveJson(JSONObject().put("id", id).toString()))
        envelope.optBoolean("ok", false) && envelope.optBoolean("alive", false)
    }.getOrDefault(false)

    private fun errorText(envelope: JSONObject): String {
        val error = envelope.optJSONObject("error") ?: return "原生层没给原因"
        val kind = error.optString("kind", "unknown")
        val message = error.optString("message", "")
        return if (message.isEmpty()) kind else message
    }
}

internal class PtyOpened(val pid: Long, val cols: Int, val rows: Int)
