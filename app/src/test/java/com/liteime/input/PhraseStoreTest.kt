package com.liteime.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class PhraseStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun addReloadKeepsOrderAndUtf8Text() {
        val file = File(tmp.root, "phrases.tsv")
        val store = PhraseStore(file)
        store.load()
        assertNull(store.add("您好，今天西安天气不错。"))
        assertNull(store.add("收到 👍"))
        assertNull(store.add("第二行\n要合并\t为单行"))
        assertEquals(3, store.count())
        // 最新的排最前，换行/制表符被规整为空格
        assertEquals(listOf("第二行 要合并 为单行", "收到 👍", "您好，今天西安天气不错。"), store.all())

        val reloaded = PhraseStore(file).also { it.load() }
        assertEquals(listOf("第二行 要合并 为单行", "收到 👍", "您好，今天西安天气不错。"), reloaded.all())
        assertFalse(file.readText(Charsets.UTF_8).contains("您好"))
        assertFalse(File(tmp.root, "phrases.tsv.tmp").exists())
    }

    @Test
    fun invalidInputsAreRejected() {
        val file = File(tmp.root, "reject.tsv")
        val store = PhraseStore(file).also { it.load() }
        assertTrue(store.add("   ").orEmpty().isNotEmpty())
        assertNull(store.add("重复"))
        assertTrue(store.add("重复").orEmpty().isNotEmpty())
        assertTrue(store.add("长".repeat(PhraseStore.MAX_LEN + 1)).orEmpty().isNotEmpty())
        assertNull(store.add("长".repeat(PhraseStore.MAX_LEN)))
        assertEquals(2, store.count())
    }

    @Test
    fun removeAtAndCap() {
        val file = File(tmp.root, "cap.tsv")
        val store = PhraseStore(file).also { it.load() }
        for (i in 0 until PhraseStore.MAX_PHRASES) {
            assertNull(store.add("常用语$i"))
        }
        assertTrue(store.add("超出上限").orEmpty().isNotEmpty())
        assertEquals(PhraseStore.MAX_PHRASES, store.count())
        assertTrue(store.removeAt(0))
        assertFalse(store.removeAt(99))
        assertNull(store.add("补一条"))
        val reloaded = PhraseStore(file).also { it.load() }
        assertEquals(PhraseStore.MAX_PHRASES, reloaded.count())
        assertTrue(reloaded.all().contains("补一条"))
        assertFalse(reloaded.all().contains("常用语${PhraseStore.MAX_PHRASES - 1}"))
    }

    @Test
    fun existingBase64FileRemainsCompatible() {
        val file = File(tmp.root, "old.tsv")
        // 0.9.14 及之前用 android.util.Base64(NO_WRAP) 写盘，内容与标准无换行 Base64 完全一致
        val encoded = Base64.getEncoder().withoutPadding().encodeToString("旧版常用语".toByteArray(Charsets.UTF_8))
        file.writeText("$encoded\n", Charsets.UTF_8)
        val store = PhraseStore(file).also { it.load() }
        assertEquals(listOf("旧版常用语"), store.all())
    }
}
