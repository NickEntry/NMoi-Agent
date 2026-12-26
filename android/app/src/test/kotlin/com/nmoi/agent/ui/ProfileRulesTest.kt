package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「我」那一份身份的规矩（D515）：名字怎么规整、头像文件叫什么、缩到多大、哪些该扫掉。
 *
 * 打的是不碰 Android 的那一半。真机上那一段（解码 / 编码 / 落盘 / 扫旧文件）只有
 * 编译与真机能验，这里钉的是"算出来的东西对不对"——尤其两处容易悄悄错的地方：
 * 名字被清空之后该回到「我」而不是空串；扫旧头像时**不许**碰不是我们起的名字。
 */
class ProfileRulesTest {

    @Test
    fun 名字首尾的空白去掉() {
        assertEquals("小明", ProfileRules.cleanName("  小明  "))
    }

    @Test
    fun 名字中间连续空白并成一个() {
        assertEquals("a b c", ProfileRules.cleanName("a   b\t\t c"))
    }

    @Test
    fun 名字太长截到十二个字() {
        assertEquals("abcdefghijkl", ProfileRules.cleanName("abcdefghijklmnop"))
    }

    @Test
    fun 名字清空回到我() {
        assertEquals(ProfileRules.NAME_DEFAULT, ProfileRules.cleanName(""))
        assertEquals(ProfileRules.NAME_DEFAULT, ProfileRules.cleanName("   "))
        assertEquals(ProfileRules.NAME_DEFAULT, ProfileRules.cleanName("\n\t "))
    }

    @Test
    fun 前面的空白不占名字的字数() {
        // 先去空白再截：否则"     abcdefghijkl"会被截成一串空格 + 半截名字。
        assertEquals("abcdefghijkl", ProfileRules.cleanName("      abcdefghijkl"))
    }

    @Test
    fun 同一份字节永远同一个哈希() {
        val a = "头像".toByteArray()
        val b = "头像".toByteArray()
        assertEquals(ProfileRules.keyOf(a), ProfileRules.keyOf(b))
    }

    @Test
    fun 改一个字节哈希就变() {
        assertNotEquals(
            ProfileRules.keyOf(byteArrayOf(1, 2, 3)),
            ProfileRules.keyOf(byteArrayOf(1, 2, 4)),
        )
    }

    @Test
    fun 哈希就是标准的那一份() {
        // "abc" 的 SHA-256 是公开常量：对得上才说明这不是随手编的一个串。
        assertEquals("ba7816bf8f01cfea", ProfileRules.keyOf("abc".toByteArray()))
    }

    @Test
    fun 空字节也有哈希() {
        assertEquals("e3b0c44298fc1c14", ProfileRules.keyOf(ByteArray(0)))
    }

    @Test
    fun 文件名是十六个十六进制加扩展名() {
        val name = ProfileRules.fileName(ProfileRules.keyOf("x".toByteArray()), ProfileRules.EXT_JPEG)
        assertEquals(ProfileRules.KEY_CHARS + 4, name.length)
        assertTrue(name.endsWith(".jpg"))
        assertTrue(ProfileRules.isOurs(name))
    }

    @Test
    fun 只认我们自己起的名字() {
        assertTrue(ProfileRules.isOurs("0123456789abcdef.jpg"))
        assertTrue(ProfileRules.isOurs("0123456789abcdef.png"))
        assertFalse(ProfileRules.isOurs("0123456789abcdef.jpg.tmp"))
        assertFalse(ProfileRules.isOurs("0123456789ABCDEF.jpg"))
        assertFalse(ProfileRules.isOurs("12345.jpg"))
        assertFalse(ProfileRules.isOurs("0123456789abcdef.gif"))
        assertFalse(ProfileRules.isOurs("0123456789abcdef"))
        assertFalse(ProfileRules.isOurs(""))
    }

    @Test
    fun png进png出其余都当jpeg() {
        assertEquals(ProfileRules.EXT_PNG, ProfileRules.extOf("image/png"))
        assertEquals(ProfileRules.EXT_PNG, ProfileRules.extOf("IMAGE/PNG"))
        assertEquals(ProfileRules.EXT_JPEG, ProfileRules.extOf("image/jpeg"))
        assertEquals(ProfileRules.EXT_JPEG, ProfileRules.extOf("image/webp"))
        assertEquals(ProfileRules.EXT_JPEG, ProfileRules.extOf(null))
    }

    @Test
    fun 大图缩到长边二五六() {
        assertEquals(256 to 192, ProfileRules.scaleTo(4000, 3000))
        assertEquals(192 to 256, ProfileRules.scaleTo(3000, 4000))
    }

    @Test
    fun 小图原样不放大() {
        assertEquals(200 to 150, ProfileRules.scaleTo(200, 150))
        assertEquals(256 to 256, ProfileRules.scaleTo(256, 256))
    }

    @Test
    fun 极瘦的图不会缩成零() {
        val (w, h) = ProfileRules.scaleTo(1000, 1)
        assertEquals(256, w)
        assertEquals(1, h)
    }

    @Test
    fun 尺寸读不出来时原样返回() {
        assertEquals(0 to 0, ProfileRules.scaleTo(0, 0))
        assertEquals(-1 to 10, ProfileRules.scaleTo(-1, 10))
    }

    @Test
    fun 扫旧头像留下当前那一份() {
        val keep = "0123456789abcdef.jpg"
        val names = listOf(keep, "fedcba9876543210.png", "README.txt", "notes.md")
        assertEquals(listOf("fedcba9876543210.png"), ProfileRules.orphans(names, keep))
    }

    @Test
    fun 没有当前头像时全扫但不碰陌生的() {
        val names = listOf("0123456789abcdef.jpg", "fedcba9876543210.png", "x.jpg", ".nomedia")
        assertEquals(
            listOf("0123456789abcdef.jpg", "fedcba9876543210.png"),
            ProfileRules.orphans(names, null),
        )
    }

    @Test
    fun 目录是空的就没有该扫的() {
        assertTrue(ProfileRules.orphans(emptyList(), "0123456789abcdef.jpg").isEmpty())
    }

    @Test
    fun 原图上限与发图同一个数() {
        assertEquals(8 * 1024 * 1024, ProfileRules.MAX_SOURCE_BYTES)
    }
}