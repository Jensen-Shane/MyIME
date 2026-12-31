package com.liteime.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UserDictBlockTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun blockedCandidatePersistsAcrossReloadAndRestores() {
        val file = tmp.newFile("user_dict.tsv")
        val ud = UserDict(file).also { it.load() }
        assertFalse(ud.hasBlocked())
        assertTrue(ud.addBlocked("你好", "nihao"))
        assertFalse("重复加入返回 false", ud.addBlocked("你好", "nihao"))
        assertTrue(ud.isBlocked("你好", "nihao"))
        assertFalse(ud.isBlocked("你好", "niha")) // 仅屏蔽同一 key
        assertEquals(1, ud.blockedCount())
        ud.flush()

        val text = file.readText(Charsets.UTF_8)
        assertTrue(text.contains("B\t你好\tnihao"))

        val reloaded = UserDict(file).also { it.load() }
        assertTrue(reloaded.hasBlocked())
        assertTrue(reloaded.isBlocked("你好", "nihao"))
        assertEquals(1, reloaded.blockedCount())
        assertEquals(listOf("nihao" to "你好"), reloaded.snapshotBlocked())

        assertTrue(reloaded.removeBlocked("你好", "nihao"))
        assertFalse(reloaded.removeBlocked("你好", "nihao"))
        assertFalse(reloaded.hasBlocked())
        reloaded.flush()
        val again = UserDict(file).also { it.load() }
        assertFalse(again.hasBlocked())
    }

    @Test
    fun blockedListIsCappedAndEvictsOldest() {
        val file = tmp.newFile("cap.tsv")
        val ud = UserDict(file).also { it.load() }
        for (i in 0 until 2005) {
            assertTrue(ud.addBlocked("w$i", "k"))
        }
        assertEquals(2000, ud.blockedCount())
        assertFalse(ud.isBlocked("w0", "k"))
        assertFalse(ud.isBlocked("w4", "k"))
        assertTrue(ud.isBlocked("w5", "k"))
        assertTrue(ud.isBlocked("w2004", "k"))
        ud.flush()
        val reloaded = UserDict(file).also { it.load() }
        assertEquals(2000, reloaded.blockedCount())
        assertTrue(reloaded.isBlocked("w2004", "k"))
    }

    @Test
    fun clearAllAlsoClearsBlocked() {
        val file = tmp.newFile("clear.tsv")
        val ud = UserDict(file).also { it.load() }
        ud.addOrIncrement("你好", "nihao")
        ud.setPreferred("nihao", "你好")
        ud.addBlocked("泥嚎", "nihao")
        assertTrue(ud.hasBlocked())
        ud.clearAll()
        assertFalse(ud.hasBlocked())
        assertEquals(0, ud.blockedCount())
        assertEquals(0, ud.wordCount())
        ud.flush()
        val reloaded = UserDict(file).also { it.load() }
        assertFalse(reloaded.hasBlocked())
        assertEquals(0, reloaded.wordCount())
        assertEquals(0, reloaded.preferredCount())
    }

    @Test
    fun legacyFileWithoutBlockedLinesStillLoads() {
        val file = tmp.newFile("legacy.tsv")
        file.writeText("W\t你好\tnihao\t3\nP\tnihao\t你好\n", Charsets.UTF_8)
        val ud = UserDict(file).also { it.load() }
        assertEquals(3, ud.count("你好", "nihao"))
        assertEquals("你好", ud.preferred("nihao"))
        assertFalse(ud.hasBlocked())
    }
}
