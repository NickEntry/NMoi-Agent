package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 作者注释与示例消息（D547）。
 *
 * 这一层的判据全部围绕一件事：**写进请求的那段 JSON，形状要与 core 的
 * `Annotations` 对得上**。对不上的表现是"界面上配了、请求里没有"，
 * 而那种错不会报错、不会崩，只会静默地少一段。
 *
 * 用 `org.json` 测——它在 JVM 单测里是**桩**（每个方法抛 "not mocked"），
 * 所以这里测的是**不碰 JSON 的那一半**：`isSet` 判据、`positionLabel` 的文案、
 * 位置优先级。序列化那一半靠 CI 编过一遍 + 真机上配一次看请求。
 *
 * 这条限制是 D544 记过的（`org.json` 在 JVM 单测里是桩），别在这儿重新踩一次。
 */
class AnnotationsTest {

    // ---- 有没有配 ----

    @Test
    fun empty_note_is_not_set() {
        assertFalse(AuthorNote().isSet)
        assertFalse(Annotations().isSet)
    }

    @Test
    fun whitespace_only_note_is_not_set() {
        // 判据是 `trim()` 之后非空（与 core 的 `AuthorNote::is_set` 一字不差）：
        // 只有空白的作者注释不该进请求。
        assertFalse(AuthorNote(content = "   \n\t ").isSet)
    }

    @Test
    fun note_with_content_is_set() {
        assertTrue(AuthorNote(content = "保持简短。").isSet)
        assertTrue(Annotations(note = AuthorNote(content = "保持简短。")).isSet)
    }

    @Test
    fun examples_alone_count_as_set() {
        // 只配了示例消息、没配作者注释：那一段照样要发，否则示例消息永远进不去。
        val only = Annotations(examples = listOf(ExampleLine(fromUser = true, text = "你好")))
        assertTrue(only.isSet)
    }

    @Test
    fun blank_example_lines_do_not_count() {
        val blank = Annotations(examples = listOf(ExampleLine(fromUser = true, text = "   ")))
        assertFalse(blank.isSet)
    }

    // ---- 位置文案 ----

    @Test
    fun label_says_top_when_not_using_depth() {
        assertEquals("系统提示之后", AuthorNote(atTop = true).positionLabel())
        assertEquals("最后面", AuthorNote(atTop = false).positionLabel())
    }

    @Test
    fun label_uses_depth_when_it_is_set() {
        // 界面上是**一基**：`depth = 3` 读作"从末尾数第 4 条之前"。
        // 写成三基的话用户会数错一条，而那种错只有对着请求体才看得出来。
        assertEquals("从末尾数第 4 条之前", AuthorNote(depth = 3).positionLabel())
    }

    @Test
    fun depth_wins_over_top_in_the_label() {
        // ST 的语义：`depth` 优先于 `at_top`。两个都设了的时候界面必须说清是按哪个走，
        // 否则用户以为选的是顶部、实际按深度插。
        assertEquals(
            "从末尾数第 2 条之前",
            AuthorNote(atTop = true, depth = 1).positionLabel(),
        )
    }

    @Test
    fun label_mentions_repetition() {
        assertEquals("最后面 · 每 4 条重复", AuthorNote(every = 4).positionLabel())
    }

    // ---- 默认值 ----

    @Test
    fun default_role_is_user() {
        // core 的 `InjectionRole` 默认是 `User`，而 wire 值是 `SCREAMING_SNAKE_CASE`。
        // 两边不一致的话，没设过角色的那一份会以"系统"口吻塞进去——
        // 那一段话的权重完全变了。
        assertEquals("USER", AuthorNote().role)
    }

    @Test
    fun depth_is_null_by_default() {
        // `null` = 不按深度插。写成 0 的话是"最后一条之前"，两者差很远。
        assertNull(AuthorNote().depth)
    }

    @Test
    fun default_examples_are_empty() {
        assertTrue(Annotations().examples.isEmpty())
    }

    // ---- 示例消息 ----

    @Test
    fun example_side_labels() {
        assertEquals("用户", ExampleLine(fromUser = true).sideLabel)
        assertEquals("助手", ExampleLine(fromUser = false).sideLabel)
    }

    // ---- 解析 ----

    // ---- role 归一 ----

    @Test
    fun role_normalizes_to_the_three_core_knows() {
        // core 那边 `role` 是枚举：写错大小写会让**整段**反序列化失败，
        // 于是作者注释与示例消息一起进不去请求，而界面上看起来还配着。
        assertEquals("USER", normalizeRole("user"))
        assertEquals("USER", normalizeRole(" User "))
        assertEquals("SYSTEM", normalizeRole("system"))
        assertEquals("ASSISTANT", normalizeRole("Assistant"))
    }

    @Test
    fun unknown_role_falls_back_to_user() {
        // 认不出的退回默认：它是这三者里最不容易"改变权重"的一个。
        assertEquals("USER", normalizeRole(""))
        assertEquals("USER", normalizeRole("机器人"))
        assertEquals("USER", normalizeRole("SYSTEMS"))
    }

    @Test
    fun blank_input_parses_to_empty() {
        assertFalse(parseAnnotations(null).isSet)
        assertFalse(parseAnnotations("").isSet)
        assertFalse(parseAnnotations("   ").isSet)
    }
}
