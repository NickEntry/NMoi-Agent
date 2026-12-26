package com.nmoi.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 进程级的「哪个会话在跑」（D601，issue #3 第二步）。
 *
 * `reconcile` 是「重进页面时以原生为准」的那一下：本地以为在跑、原生说没跑，
 * 返回 true 让调用方把状态收干净；反过来（本地没记、原生在跑）只补记，不收。
 */
class GeneratingTrackerTest {

    @Test
    fun `本地以为在跑而原生没跑时要收`() {
        val sid = "tracker-test-a"
        GeneratingTracker.mark(sid, true)
        try {
            assertTrue(GeneratingTracker.isRunning(sid))
            assertTrue(GeneratingTracker.reconcile(sid, nativeRunning = false))
            assertFalse("收过之后本地不该再记着", GeneratingTracker.isRunning(sid))
        } finally {
            GeneratingTracker.mark(sid, false)
        }
    }

    @Test
    fun `原生还在跑时不收并补记`() {
        val sid = "tracker-test-b"
        GeneratingTracker.mark(sid, false)
        try {
            assertFalse(GeneratingTracker.reconcile(sid, nativeRunning = true))
            assertTrue("原生说在跑就要记上", GeneratingTracker.isRunning(sid))
        } finally {
            GeneratingTracker.mark(sid, false)
        }
    }

    @Test
    fun `两边都说没跑就什么都不做`() {
        val sid = "tracker-test-c"
        GeneratingTracker.mark(sid, false)
        assertFalse(GeneratingTracker.reconcile(sid, nativeRunning = false))
        assertFalse(GeneratingTracker.isRunning(sid))
        assertEquals(null, GeneratingTracker.sessionFor(sid))
    }
}
