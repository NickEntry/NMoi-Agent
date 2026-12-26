package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 作者注释的会话级覆盖（D554）：**三态**的判据。
 *
 * 这一层要证明的只有一件事：`跟随` / `单设` / `关掉` 在"要发哪一份"上真的分得开。
 * 分不开的表现是静默的——要么别的会话跟着变，要么用户明明关掉了却还在发，
 * 两种都不会报错、不会崩，只会让人怀疑自己。
 *
 * 用 `org.json` 的那一半不在这里测（它在 JVM 单测里是桩，D544 记过）：
 * 这里只碰纯逻辑的三条函数。
 */
class ConversationAnnotationsTest {

    private val assistant = Annotations(note = AuthorNote(content = "助手那份旁白。"))

    // ---- 跟随 ----

    @Test
    fun follow_uses_the_assistant_copy() {
        val chosen = effectiveAnnotations(AnnotationsSource.Follow, assistant)
        assertEquals(assistant, chosen)
    }

    @Test
    fun follow_with_empty_assistant_sends_nothing() {
        // 助手也没配：一个字都不发，而不是发一段空 JSON。
        assertNull(effectiveAnnotations(AnnotationsSource.Follow, Annotations()))
    }

    // ---- 单设 ----

    @Test
    fun own_overrides_the_assistant_copy() {
        val own = Annotations(note = AuthorNote(content = "这一条自己的旁白。"))
        val chosen = effectiveAnnotations(AnnotationsSource.Own(own), assistant)
        assertEquals(own, chosen)
        // 关键：**不是**助手那份。这一条要是返回了助手那份，就是"改了没生效"。
        assertFalse(chosen == assistant)
    }

    // ---- 关掉 ----

    @Test
    fun own_and_empty_sends_nothing_even_when_assistant_has_content() {
        // 第三态的全部意思：这一条明确不要，所以助手那份也不许顶上来。
        // 写成 `Follow` 的话，用户看到的就是"我关了它还在"。
        assertNull(effectiveAnnotations(AnnotationsSource.Own(Annotations()), assistant))
    }

    @Test
    fun own_with_only_blank_content_counts_as_off() {
        // 内容只有空白 = 关掉（与 core 的 `AuthorNote::is_set` 同一个判据）。
        val blank = Annotations(note = AuthorNote(content = "  \n\t "))
        assertNull(effectiveAnnotations(AnnotationsSource.Own(blank), assistant))
    }

    @Test
    fun own_with_examples_only_still_sends() {
        // 只配了示例消息也算"设了"：那一段照样要发，否则示例消息永远进不去。
        val only = Annotations(examples = listOf(ExampleLine(fromUser = true, text = "你好")))
        assertEquals(only, effectiveAnnotations(AnnotationsSource.Own(only), assistant))
    }

    // ---- 库里读出来的三态 ----

    @Test
    fun missing_document_follows() {
        assertEquals(sourceOf(false, null), AnnotationsSource.Follow)
    }

    @Test
    fun present_and_readable_is_own() {
        val own = Annotations(note = AuthorNote(content = "单设"))
        assertEquals(AnnotationsSource.Own(own), sourceOf(true, own))
    }

    @Test
    fun present_but_unreadable_follows_instead_of_turning_off() {
        // 文档坏了（读不出来）→ 跟随。**不能当成关掉**：那会让助手那份静默消失，
        // 而用户会以为是自己手滑清空的。
        assertEquals(AnnotationsSource.Follow, sourceOf(true, null))
    }

    // ---- 那一行文案 ----

    @Test
    fun state_label_separates_the_three_cases() {
        assertEquals("跟随助手", annotationsStateLabel(AnnotationsSource.Follow))
        assertEquals(
            "这一条单设",
            annotationsStateLabel(
                AnnotationsSource.Own(Annotations(note = AuthorNote(content = "x"))),
            ),
        )
        assertEquals(
            "这一条关掉",
            annotationsStateLabel(AnnotationsSource.Own(Annotations())),
        )
    }
}
