package com.liteime.input

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ContextModelNextTest {

    private lateinit var dir: File
    private lateinit var file: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("liteime-next-test").toFile()
        file = File(dir, "context.tsv")
    }

    @After
    fun tearDown() {
        file.delete()
        File(dir, "context.tsv.tmp").delete()
        dir.delete()
    }

    @Test
    fun nextSuggestionsOrdersAndStripsPrefix() {
        val model = ContextModel(file)
        model.addPair("中国", "中国人民", 5)
        model.addPair("中国", "银行", 3)
        model.addPair("中国", "人民", 2)
        model.addPair("北京", "大学", 4)

        val out = model.nextSuggestions("中国", "中国")
        assertEquals(listOf("人民", "银行"), out.map { it.display })
        assertEquals("中国人民", out[0].learnedNext)
        assertEquals(listOf("大学"), model.nextSuggestions("北京", "北京").map { it.display })
        assertTrue(model.nextSuggestions("上海").isEmpty())
        assertTrue(model.nextSuggestions("中国", "人民").none { it.display == "人民" })
    }

    @Test
    fun nextSuggestionsSurvivesReloadAndClear() {
        val model = ContextModel(file)
        model.addPair("交通", "工程", 4)
        model.addPair("交通", "运输", 2)
        model.flush()

        val reloaded = ContextModel(file)
        reloaded.load()
        assertEquals(listOf("工程", "运输"), reloaded.nextSuggestions("交通").map { it.display })

        reloaded.clear()
        reloaded.flush()
        assertTrue(reloaded.nextSuggestions("交通").isEmpty())
    }

    @Test
    fun reinforcementUpdatesRanking() {
        val model = ContextModel(file)
        model.addPair("今天", "天气", 1)
        model.addPair("今天", "晚上", 2)
        assertEquals("晚上", model.nextSuggestions("今天").first().display)
        model.addPair("今天", "天气", 3)
        assertEquals("天气", model.nextSuggestions("今天").first().display)
    }
}
