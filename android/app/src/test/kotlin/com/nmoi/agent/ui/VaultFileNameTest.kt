package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 密钥仓的文件名规则（审查第 5 条）。
 *
 * 这一组只测**纯函数**：不碰文件系统、不碰 Android Keystore，所以能在 JVM 上跑。
 * AAD 那条（换文件之后解不开）必须真机/模拟器验——它要真的 Keystore 与 AES-GCM。
 *
 * 为什么文件名规则值得单独钉：它错了不会报错，只会让**两份密钥落到同一个文件上**，
 * 后存的那份覆盖先存的。用户看到的是"我配了两个供应商，只有一个的密钥是对的"，
 * 而日志里一个字都没有。
 */
class VaultFileNameTest {

    // ---- 供应商 ----

    @Test
    fun `正常的 id 拼成 provider 前缀`() {
        assertEquals("provider-openai.bin", providerFileName("openai"))
        assertEquals("provider-my-provider_2.bin", providerFileName("my-provider_2"))
    }

    @Test
    fun `老的 default 沿用不带 id 的文件名`() {
        // 升级上来的用户不该因为文件名变了而重填密钥。
        assertEquals("provider.bin", providerFileName("default"))
    }

    @Test
    fun `非法字符直接拒绝而不是过滤`() {
        // 这一条是这次改动的核心：以前是 filter，`a/b` 会变成 `ab`。
        assertNull(providerFileName("a/b"))
        assertNull(providerFileName("../escape"))
        assertNull(providerFileName("a b"))
        assertNull(providerFileName("a\\b"))
        assertNull(providerFileName("a.b"))
        assertNull(providerFileName(""))
        // 中文是**允许**的：`Char.isLetterOrDigit()` 对汉字返回 true，
        // 而文件名里有汉字没有问题（Linux 上就是普通字节）。
        // 这里钉住它，免得以后有人"顺手加个 ASCII 限制"把中文供应商 id 弄坏。
        assertEquals("provider-中文.bin", providerFileName("中文"))
    }

    @Test
    fun `两个不同的 id 不会被折叠成同一个文件名`() {
        // 以前 `a/b` 与 `ab` 都变成 `provider-ab.bin`，互相覆盖。
        // 现在前者被拒，后者正常——两者不再相撞。
        assertNull(providerFileName("a/b"))
        assertEquals("provider-ab.bin", providerFileName("ab"))
        assertNotEquals(providerFileName("a/b"), providerFileName("ab"))
    }

    // ---- 多 Key 池 ----

    @Test
    fun `池用自己的前缀`() {
        assertEquals("pool-openai.bin", poolFileName("openai"))
    }

    @Test
    fun `池与供应商永远不会撞在同一个文件名上`() {
        // 审查第 5 条点名的那一对：
        // 供应商 id 叫 `keys-openai`，与 `openai` 的池。
        // 以前两者都是 `provider-keys-openai.bin`。
        val provider = providerFileName("keys-openai")
        val pool = poolFileName("openai")
        assertEquals("provider-keys-openai.bin", provider)
        assertEquals("pool-openai.bin", pool)
        assertNotEquals(provider, pool)
    }

    @Test
    fun `同一个 id 的池与供应商是两个文件`() {
        assertNotEquals(providerFileName("x"), poolFileName("x"))
    }

    @Test
    fun `池的 id 也拒绝非法字符`() {
        assertNull(poolFileName("a/b"))
        assertNull(poolFileName(""))
        assertNull(poolFileName("../x"))
    }

    // ---- 掩码（这一条以前没测过，顺手钉住） ----

    @Test
    fun `掩码保留前后各几位`() {
        assertEquals("sk-****9f3a", maskSecret("sk-abcdef123456789f3a"))
    }

    @Test
    fun `太短的密钥全星`() {
        // 短串的前 3 位本身就已经是很大一部分信息了。
        assertEquals("********", maskSecret("abc12345"))
        // 空串给空串（不是全星）：界面上"没配"与"配了个空的"是两回事。
        assertEquals("", maskSecret(""))
        assertEquals("", maskSecret("   "))
    }
}
