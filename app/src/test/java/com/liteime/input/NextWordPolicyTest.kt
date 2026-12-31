package com.liteime.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NextWordPolicyTest {

    @Test
    fun displayStripsRepeatedPrefixAndKeepsLearnedNext() {
        val pairs = listOf("中国人民" to 5, "人民" to 2, "中国" to 9)
        val out = NextWordPolicy.select("中国", "中国", pairs)
        assertEquals(1, out.size)
        assertEquals("人民", out[0].display)
        // 次数更高且排序靠前的「中国人民」被保留为原始学习项，便于选中后正确强化计数
        assertEquals("中国人民", out[0].learnedNext)
        assertEquals("大学", NextWordPolicy.displayFor("北京", "大学"))
        assertEquals("学", NextWordPolicy.displayFor("大学", "大学学"))
        assertNull(NextWordPolicy.displayFor("中国", "中国"))
    }

    @Test
    fun sortsByCountDescThenStableTieBreak() {
        val pairs = listOf(
            "北京" to 2,
            "大学" to 5,
            "经济" to 2,
            "上海" to 2,
            "文化" to 5
        )
        val out = NextWordPolicy.select("中国", null, pairs)
        assertEquals(listOf("大学", "文化", "上海", "北京", "经济"), out.map { it.display })
        assertEquals(listOf("大学", "文化"), out.take(2).map { it.display })
    }

    @Test
    fun limitsToRequestedCountAfterDedupe() {
        val pairs = listOf(
            "中国人民" to 8,
            "人民" to 7,
            "银行" to 6,
            "经济" to 5,
            "文化" to 4,
            "历史" to 3,
            "足球" to 2,
            "科技" to 1
        )
        val out = NextWordPolicy.select("中国", null, pairs, limit = 6)
        assertEquals(6, out.size)
        assertEquals("人民", out[0].display)
        assertEquals("中国人民", out[0].learnedNext)
        assertEquals(listOf("人民", "银行", "经济", "文化", "历史", "足球"), out.map { it.display })
        assertTrue(out.map { it.display }.distinct().size == out.size)
    }

    @Test
    fun filtersInvalidLongLowCountAndCurrentWord() {
        val pairs = listOf(
            "人民" to 5,
            "" to 10,
            "abc" to 10,
            "人民abc" to 9,
            "这是超过十六个汉字长度限制的下一词测试内容啊" to 12,
            "低频" to 0,
            "负频" to -2,
            "人民" to 1
        )
        val out = NextWordPolicy.select("中国", null, pairs, minCount = 2)
        assertEquals(listOf("人民"), out.map { it.display })

        val skipCurrent = NextWordPolicy.select("中国", "人民", listOf("人民" to 5, "银行" to 3))
        assertEquals(listOf("银行"), skipCurrent.map { it.display })
    }

    @Test
    fun emptyInputsReturnNoSuggestions() {
        assertTrue(NextWordPolicy.select("", null, listOf("人民" to 1)).isEmpty())
        assertTrue(NextWordPolicy.select("abc", null, listOf("人民" to 1)).isEmpty())
        assertTrue(NextWordPolicy.select("中国", null, emptyList()).isEmpty())
        assertTrue(NextWordPolicy.select("中国", null, listOf("人民" to 3), limit = 0).isEmpty())
    }

    /** 固定评测集：锁定常见词语搭配的排序、前缀剥离与覆盖率（不引入外部模型或运行时数据）。 */
    @Test
    fun fixedEvaluationFixtureMeetsGate() {
        data class EvalCase(val prev: String, val current: String, val pairs: List<Pair<String, Int>>, val expected: List<String>)

        val cases = listOf(
            EvalCase("中国", "中国", listOf("人民" to 6, "中国人民" to 2, "银行" to 4, "经济" to 4, "文化" to 1, "历史" to 1, "足球" to 2), listOf("人民", "银行", "经济", "足球")),
            EvalCase("北京", "北京", listOf("大学" to 8, "天气" to 3, "交通" to 2, "市" to 2, "欢迎你" to 1, "时间" to 1), listOf("大学", "天气", "交通", "市")),
            EvalCase("交通", "交通", listOf("工程" to 9, "运输" to 4, "安全" to 3, "大学" to 2, "拥堵" to 1), listOf("工程", "运输", "安全")),
            EvalCase("长安", "长安", listOf("大学" to 7, "汽车" to 1, "区" to 1, "街" to 1), listOf("大学", "汽车", "区", "街")),
            EvalCase("电脑", "电脑", listOf("科学" to 6, "技术" to 4, "专业" to 3, "网络" to 2), listOf("科学", "技术", "专业")),
            EvalCase("人工", "人工", listOf("智能" to 8, "人工智能" to 2, "操作" to 1), listOf("智能", "操作")),
            EvalCase("谢谢", "谢谢", listOf("你" to 5, "大家" to 3, "老师" to 1), listOf("你", "大家", "老师")),
            EvalCase("今天", "今天", listOf("天气" to 6, "晚上" to 2, "下午" to 1), listOf("天气", "晚上", "下午")),
            EvalCase("明天", "明天", listOf("早上" to 4, "见" to 3, "考试" to 1), listOf("早上", "见", "考试")),
            EvalCase("西安", "西安", listOf("交通" to 7, "交通大学" to 2, "大学" to 1), listOf("交通", "大学"))
        )

        var top1 = 0
        var top6 = 0
        for (c in cases) {
            val out = NextWordPolicy.select(c.prev, c.current, c.pairs)
            assertTrue(out.none { it.display.startsWith(c.prev) })
            assertFalse(out.any { it.display == c.prev || it.display.isEmpty() })
            if (out.firstOrNull()?.display == c.expected.first()) top1++
            val displays = out.take(6).map { it.display }
            if (c.expected.all { it in displays }) top6++
        }
        val top1Rate = top1.toDouble() / cases.size
        assertTrue("hit@1=$top1Rate should be >= 0.8", top1Rate >= 0.8)
        assertEquals("hit@6 should cover all expected entries", cases.size, top6)
    }
}
