package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 按档位的整段 JSON（D540）。
 *
 * 判据只有两条：**写歪的要拦住**、**写对的不能冤杀**。前者容易，后者才是这一条的
 * 全部难度——一个会误伤的校验比没有更坏（用户会开始怀疑"到底什么才算对"）。
 *
 * 用纯字符串测：`org.json` 在 JVM 单测里是桩，用了它这条判据就只能在真机上验。
 */
class ReasoningTiersTest {

    @Test
    fun `用户举的那个例子要过`() {
        assertNull(
            ReasoningTiers.problem(
                """{"thinking":{"type":"disabled"},"reasoning_effort":"none"}""",
            ),
        )
    }

    @Test
    fun `空着等于没配`() {
        assertNull(ReasoningTiers.problem(""))
        assertNull(ReasoningTiers.problem("   "))
    }

    @Test
    fun `半截的 JSON 要拦住`() {
        assertNotNull(ReasoningTiers.problem("""{"thinking":{"type":"disabled"}"""))
        // 多一个 `}`：配平那一遍会当场发现
        assertNotNull(ReasoningTiers.problem("""{"a":1}}"""))
        // 引号没闭合：括号看起来配平，但字符串还开着
        assertNotNull(ReasoningTiers.problem("""{"a": "没闭合}"""))
    }

    @Test
    fun `不是对象的一律拦住`() {
        assertNotNull(ReasoningTiers.problem("""["a","b"]"""))
        assertNotNull(ReasoningTiers.problem("""high"""))
        assertNotNull(ReasoningTiers.problem("""{"a":1} trailing"""))
    }

    @Test
    fun `空对象等于什么都不发`() {
        assertNotNull(ReasoningTiers.problem("{}"))
    }

    @Test
    fun `字符串里的括号不参与配平`() {
        // 值里带 `}` 不算数——这是最容易写歪的一处
        assertNull(ReasoningTiers.problem("""{"note":"别被 } 骗了","x":1}"""))
        assertNull(ReasoningTiers.problem("""{"note":"转义 \" 也不该乱","x":1}"""))
    }

    @Test
    fun `每一档都有标签与示例`() {
        for (kind in ReasoningTiers.ALL) {
            assertEquals(kind.label, ReasoningTiers.label(kind.key))
            assertNull(
                "示例本身得是合法的：${kind.key}",
                ReasoningTiers.problem(kind.example),
            )
        }
        // 认不出的键原样回显，不崩
        assertEquals("weird", ReasoningTiers.label("weird"))
    }
}
