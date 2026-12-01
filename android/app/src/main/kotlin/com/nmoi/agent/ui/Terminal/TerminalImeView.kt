package com.nmoi.agent.ui.Terminal

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

/**
 * 终端要的那个输入法连接（D482）。
 *
 * # 为什么不能用一个 `BasicTextField`
 *
 * 上一版把 `BasicTextField` 藏在画布下面，靠"文本变了"来推断敲了什么。它有三个洞：
 *
 * 1. **退格收不到**。输入框的值永远是空串（每次 `onValueChange` 都清空），
 *    IME 的删除是 `deleteSurroundingText(1, 0)`——没有内容可删，就不会触发回调。
 * 2. **回车收不到**。`ImeAction.None` 时 IME 不画"确认"键；`singleLine = true` 时
 *    换行也进不来。
 * 3. **组合输入**（拼音）只有 `commitText` 那一下能拿到，`setComposingText`
 *    与 `finishComposingText` 的时序拿不到。
 *
 * 所以这一层直接实现 [InputConnection]：IME 想干什么就告诉我们，我们原样交给 PTY。
 * 这是 Termux 那条路，也是唯一能同时解决上面三个洞的做法。
 *
 * # 三条对应关系
 *
 * | IME 的动作 | 发什么 |
 * |---|---|
 * | `commitText("abc")` | `abc` 的 UTF-8 字节 |
 * | `deleteSurroundingText(n, 0)` | `n` 个 `0x7F`（DEL） |
 * | `sendKeyEvent(ENTER)` | `0x0D`（CR） |
 * | `setComposingText(...)` | **什么都不发**——那是候选阶段 |
 *
 * 第四条是关键：拼音打到一半就把字节写进 PTY，shell 里会多出一串字母。
 * 候选确认走的是 `commitText`，那时候才发。
 *
 * # 为什么是 `View` 不是 `EditText`
 *
 * `EditText` 自带一份文本缓冲，而我们**不想要任何缓冲**：终端里"已经发出去的字符"
 * 由 shell 自己回显，本地再存一份就会出现"屏幕上两份"。一个空的 `View` 加上
 * 自己实现的 `InputConnection`，正好只有"键盘 → 字节"这一条路。
 */
internal class TerminalImeView(context: Context) : View(context) {

    /** 收到字节时回调。由界面那一侧接到 `TerminalSession.send`。 */
    var onBytes: ((ByteArray) -> Unit)? = null

    /** 候选阶段的状态（拼音还没上屏）。只用于诊断，不参与发送。 */
    var composing: Boolean = false
        private set

    init {
        // 三个都要：没有它们，这个 View 拿不到焦点、也就拿不到 IME。
        isFocusable = true
        isFocusableInTouchMode = true
        // 不可见但不占位：它在画布下面，1dp。`INVISIBLE` 拿不到焦点，所以用 alpha。
        alpha = 0f
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // `TYPE_NULL` 会让部分输入法退化成"只发按键"；`TYPE_CLASS_TEXT` 才有候选词。
        // 两者都不加 `TYPE_TEXT_FLAG_MULTI_LINE`——终端里没有"多行输入框"这回事。
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        // `IME_ACTION_NONE` + `IME_FLAG_NO_FULLSCREEN`：全屏输入法会把终端顶掉，
        // 而用户要看着输出敲。
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI
        outAttrs.initialCapsMode = 0

        return object : BaseInputConnection(this, false) {

            /**
             * 上屏。`text` 可能一次好几个字（输入法一次 commit "你好"），全发。
             */
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                composing = false
                val raw = text?.toString().orEmpty()
                if (raw.isEmpty()) return true
                // 输入法给的是 `\n`，终端要 `\r`。
                onBytes?.invoke(raw.replace("\n", "\r").toByteArray(Charsets.UTF_8))
                return true
            }

            /**
             * 候选阶段（拼音还没选字）。**一个字都不发**。
             *
             * 但要把状态记下来：有些输入法在候选阶段就调 `deleteSurroundingText`
             * （改拼音），那时候删的不是终端里的字。
             */
            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                composing = text?.isNotEmpty() == true
                return true
            }

            override fun finishComposingText(): Boolean {
                composing = false
                return true
            }

            /**
             * 删除。**这是上一版完全收不到的那一个**。
             *
             * IME 的退格几乎都走这里（`deleteSurroundingText(1, 0)`），而不是
             * `sendKeyEvent(KEYCODE_DEL)`——所以只接按键是接不到退格的。
             *
             * `beforeLength` 是光标前要删几个：输入法整词删除时会给大于 1 的数，
             * 那就删几个。`afterLength`（光标后）终端里没有对应概念，忽略。
             */
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (composing) {
                    // 候选阶段删的是拼音，不是终端里的字。
                    return true
                }
                val count = beforeLength.coerceIn(0, MAX_DELETE)
                if (count <= 0) return true
                // 一次发一段而不是发 count 次：少几次 JNI 往返。
                onBytes?.invoke(ByteArray(count) { 0x7F })
                return true
            }

            override fun deleteSurroundingTextInCodePoints(
                beforeLength: Int,
                afterLength: Int,
            ): Boolean = deleteSurroundingText(beforeLength, afterLength)

            /**
             * 硬件键与部分输入法的"确认"键。
             *
             * 回车这里收：IME 的"确认"、外接键盘的 Enter、以及部分输入法把
             * 换行当按键发的那种，都走这一条。
             */
            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action != KeyEvent.ACTION_DOWN) return true
                when (event.keyCode) {
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        onBytes?.invoke(byteArrayOf(0x0D))
                        return true
                    }

                    KeyEvent.KEYCODE_DEL -> {
                        onBytes?.invoke(byteArrayOf(0x7F))
                        return true
                    }

                    KeyEvent.KEYCODE_FORWARD_DEL -> {
                        // 终端里没有"删除光标后"这回事，发一个 DEL 已经是最接近的。
                        onBytes?.invoke(byteArrayOf(0x7F))
                        return true
                    }

                    KeyEvent.KEYCODE_TAB -> {
                        onBytes?.invoke(byteArrayOf(0x09))
                        return true
                    }

                    KeyEvent.KEYCODE_ESCAPE -> {
                        onBytes?.invoke(byteArrayOf(0x1B))
                        return true
                    }

                    KeyEvent.KEYCODE_DPAD_UP -> {
                        onBytes?.invoke("\u001b[A".toByteArray())
                        return true
                    }

                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        onBytes?.invoke("\u001b[B".toByteArray())
                        return true
                    }

                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        onBytes?.invoke("\u001b[C".toByteArray())
                        return true
                    }

                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        onBytes?.invoke("\u001b[D".toByteArray())
                        return true
                    }
                }
                return super.sendKeyEvent(event)
            }

            /** 输入法问"光标前有什么"。终端里没有本地缓冲，一律回空。 */
            override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence = ""

            override fun getTextAfterCursor(length: Int, flags: Int): CharSequence = ""

            override fun getSelectedText(flags: Int): CharSequence? = null

            override fun getCursorCapsMode(reqModes: Int): Int = 0

            /**
             * 提取文本（全屏输入法用）。回一个空壳而不是 null：
             * 有的输入法拿到 null 会以为这个输入框不支持编辑，直接不弹候选。
             */
            override fun getExtractedText(
                request: android.view.inputmethod.ExtractedTextRequest,
                flags: Int,
            ): android.view.inputmethod.ExtractedText =
                android.view.inputmethod.ExtractedText().apply {
                    text = ""
                    startOffset = 0
                    selectionStart = 0
                    selectionEnd = 0
                }
        }
    }

    /**
     * 本地的按键兜底：外接键盘 / 实体键。
     *
     * 输入法那一条走 [onCreateInputConnection]；这一条只管"真按键"。
     * 两条都接到同一个回调上，所以**不会重复发**——`sendKeyEvent` 在 IME 那条路里
     * 已经拦下了，走不到这里。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val handled = onBytes
        if (handled == null) return super.onKeyDown(keyCode, event)
        val bytes: ByteArray? = when (keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> byteArrayOf(0x0D)
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL -> byteArrayOf(0x7F)
            KeyEvent.KEYCODE_TAB -> byteArrayOf(0x09)
            KeyEvent.KEYCODE_ESCAPE -> byteArrayOf(0x1B)
            KeyEvent.KEYCODE_DPAD_UP -> "\u001b[A".toByteArray()
            KeyEvent.KEYCODE_DPAD_DOWN -> "\u001b[B".toByteArray()
            KeyEvent.KEYCODE_DPAD_RIGHT -> "\u001b[C".toByteArray()
            KeyEvent.KEYCODE_DPAD_LEFT -> "\u001b[D".toByteArray()
            else -> null
        }
        if (bytes != null) {
            handled(bytes)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private companion object {
        /**
         * 一次最多删多少。挡的是"输入法报了一个荒谬的数"——
         * 真按 `beforeLength` 发几十万字节会把 PTY 写爆。
         */
        const val MAX_DELETE = 256
    }
}
