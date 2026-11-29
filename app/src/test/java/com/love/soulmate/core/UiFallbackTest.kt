package com.love.soulmate.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fallback 不能把空响应或错误输出当成当前屏幕树。 */
class UiFallbackTest {

    @Test
    fun `valid hierarchy is accepted`() {
        assertTrue(Ui.isValidFallbackHierarchy("<hierarchy><node text=\"ok\"/></hierarchy>"))
    }

    @Test
    fun `empty or whitespace output is rejected`() {
        assertFalse(Ui.isValidFallbackHierarchy(""))
        assertFalse(Ui.isValidFallbackHierarchy(" \n\t"))
    }

    @Test
    fun `shell error without hierarchy is rejected`() {
        assertFalse(Ui.isValidFallbackHierarchy("ERROR: could not get idle state."))
        assertFalse(Ui.isValidFallbackHierarchy("cat: /sdcard/_ui.xml: No such file"))
        assertFalse(Ui.isValidFallbackHierarchy("<node text=\"stale\"/>"))
    }

    @Test
    fun `truncated hierarchy is rejected`() {
        assertFalse(Ui.isValidFallbackHierarchy("<hierarchy><node text=\"partial\"/>"))
        assertFalse(Ui.isValidFallbackHierarchy("<hierarch"))
    }
}
