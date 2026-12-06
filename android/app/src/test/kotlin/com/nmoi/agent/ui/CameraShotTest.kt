package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 拍照的中间文件（D518）。
 *
 * 打的是不碰 `File`、不碰 `FileProvider` 的那一半：名字认不认得出、扫的时候删哪几份。
 * "删错文件"这件事在缓存目录里最不容易被发现——删掉的是一张刚拍的照片，
 * 界面上只会是"这张照片没读出来"。
 */
class CameraShotTest {

    @Test
    fun 自己的名字认得出来() {
        assertTrue(CameraShot.isOurs("nmoi-shot-1765000000000.jpg"))
        assertTrue(CameraShot.isOurs("nmoi-shot-1.jpg"))
        assertFalse(CameraShot.isOurs("nmoi-shot-.jpg"))
        assertFalse(CameraShot.isOurs("nmoi-shot-1765000000000.jpg.tmp"))
        assertFalse(CameraShot.isOurs("nmoi-shot-1765000000000.png"))
        assertFalse(CameraShot.isOurs("shot-1765000000000.jpg"))
        assertFalse(CameraShot.isOurs("NMOI-SHOT-1765000000000.jpg"))
        assertFalse(CameraShot.isOurs(""))
    }

    @Test
    fun 生成的名字自己认得出() {
        val name = CameraShot.nameOf(1765000000000)
        assertEquals("nmoi-shot-1765000000000.jpg", name)
        assertTrue(CameraShot.isOurs(name))
    }

    @Test
    fun 扫描时留下最新两份() {
        val names = listOf(
            "nmoi-shot-3000.jpg",
            "nmoi-shot-2000.jpg",
            "nmoi-shot-1000.jpg",
        )
        assertEquals(listOf("nmoi-shot-1000.jpg"), CameraShot.stale(names))
        assertTrue(CameraShot.stale(names, keep = 3).isEmpty())
        assertTrue(CameraShot.stale(names, keep = 0).size == 3)
    }

    @Test
    fun 扫描时不碰别人的文件() {
        val names = listOf(
            "nmoi-shot-3000.jpg",
            "README.txt",
            "nmoi-share-1.png",
            "",
        )
        // 只有一份自己拍的、又只留两份：什么都不删。
        assertTrue(CameraShot.stale(names).isEmpty())
        // 一份都不留时，名单里也只出现**自己的**那一份。
        assertEquals(listOf("nmoi-shot-3000.jpg"), CameraShot.stale(names, keep = 0))
    }
}