package com.liteime.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 候选池回归测试：直接读取打包词典跑纯 Kotlin 引擎，不依赖 Android。 */
class PinyinEngineTest {

    private fun engineWithUser(): Pair<PinyinEngine, UserDict> {
        val candidates = listOf(
            File("src/main/assets/pinyin_dict.bin"),
            File("app/src/main/assets/pinyin_dict.bin"),
            File("../app/src/main/assets/pinyin_dict.bin")
        )
        val f = candidates.firstOrNull { it.exists() } ?: error("pinyin_dict.bin not found")
        val dict = PinyinDict(f.readBytes())
        val tmp = File.createTempFile("liteime_test_user", ".tsv").apply { deleteOnExit() }
        val user = UserDict(tmp).also { it.load() }
        return PinyinEngine(dict, user) to user
    }

    private fun engine(): PinyinEngine = engineWithUser().first

    @Test
    fun poolHasAtLeast20PagesAndNoDuplicates() {
        val e = engine()
        val samples = listOf(
            "w", "ni", "shi", "nihao", "nihaozhelis", "nihaozhe",
            "woshizhongguoren", "zhelishizhonghuarenmingongguo",
            "zhelishi", "zheli", "zhongguo", "xuexiao", "woyaoqu",
            "nihaozhelis" + "hi", "zhelishizhonghuarenmingongheguoazhe"
        )
        for (raw in samples) {
            val t0 = System.nanoTime()
            val list = e.candidates(raw, PinyinEngine.CANDIDATE_LIMIT, null)
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            println("[$raw] n=${list.size} pages=${(list.size + 6) / 7} ${"%.1f".format(ms)}ms top=${list.take(7).joinToString("/") { it.text }}")
            assertTrue("$raw count=${list.size}", list.size >= 140 || raw.length > 20 && list.size >= 100)
            assertEquals("$raw duplicate", list.size, list.map { it.text }.toSet().size)
            assertTrue("$raw pages", list.size >= 140)
        }
    }

    @Test
    fun microsoftStyleLongSentenceOrderingPreserved() {
        val e = engine()
        val raw = "zhelishizhonghuarenmingongheguo"
        val list = e.candidates(raw, PinyinEngine.CANDIDATE_LIMIT, null)
        val top = list.take(7).map { it.text }
        println("long top7=$top")
        assertEquals("这里是中华人民共和国", top[0])
        assertTrue("second should be short prefix: $top", top[1] == "这里是")
        assertTrue("third should be shorter prefix: $top", top[2] == "这里")
        assertTrue("contains zheli homophones: $top", top.contains("哲理") || list.take(14).any { it.text == "哲理" })
    }

    @Test
    fun fuzzyEnabledKeepsLongSentenceMicrosoftOrdering() {
        val e = engine()
        e.setFuzzy(FuzzyConfig(pingqiao = true, nasal = true))
        val long = e.candidates("zhelishizhonghuarenmingongheguo", PinyinEngine.CANDIDATE_LIMIT, null)
        val top = long.take(7).map { it.text }
        println("fuzzy long top7=$top")
        assertEquals("这里是中华人民共和国", top[0])
        assertEquals("这里是", top[1])
        assertEquals("这里", top[2])
        assertTrue("$top", long.size >= 140)
        assertTrue("fuzzy long duplicates", long.size == long.map { it.text }.toSet().size)

        val medium = e.candidates("nihao", PinyinEngine.CANDIDATE_LIMIT, null)
        println("fuzzy nihao top7=${medium.take(7).map { it.text }}")
        assertEquals("你好", medium.first().text)
        assertTrue("$medium", medium.size >= 140)

        val fuzzyShort = e.candidates("zongguo", PinyinEngine.CANDIDATE_LIMIT, null)
        println("fuzzy zongguo top14=${fuzzyShort.take(14).map { it.text }}")
        assertTrue("zonngguo should fuzzy match 中国: ${fuzzyShort.take(20)}", fuzzyShort.take(20).any { it.text == "中国" })
    }

    @Test
    fun mixedFullPinyinAndInitialsCompletesLongSentence() {
        val e = engine()
        val raw = "zhonghuarenmgonghegzhongyangrenmzhengfu"
        val t0 = System.nanoTime()
        val list = e.candidates(raw, PinyinEngine.CANDIDATE_LIMIT, null)
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        println("mixed full top14=${list.take(14).joinToString("/") { it.text }} n=${list.size} ${"%.1f".format(ms)}ms")
        assertTrue("mixed list too small: ${list.size}", list.size >= 140)
        assertEquals("mixed duplicate", list.size, list.map { it.text }.toSet().size)
        assertEquals("中华人民共和国中央人民政府", list.first().text)
        val top7 = list.take(7).map { it.text }
        assertTrue("top7 should contain 中华人民共和国: $top7", top7.contains("中华人民共和国"))
        assertTrue("top7 should contain 中华人民: $top7", top7.contains("中华人民"))
        assertTrue("top7 should contain 中华: $top7", top7.contains("中华"))
        assertTrue("mixed too slow: ${ms}ms", ms < 80.0)
    }

    @Test
    fun allInitialsShorthandCanReachLongPhrase() {
        val e = engine()
        val list = e.candidates("zhrmghg", PinyinEngine.CANDIDATE_LIMIT, null)
        println("zhrmghg top14=${list.take(14).joinToString("/") { it.text }} n=${list.size}")
        assertTrue("zhrmghg should not be empty", list.isNotEmpty())
        assertTrue("zhrmghg top14 should contain 中华人民共和国", list.take(14).any { it.text == "中华人民共和国" })
    }

    @Test
    fun mixedInputCompletesIncrementally() {
        val e = engine()
        // 纯全拼阶段 zhonghuaren 本身可完整成词（中华人），不应出现空窗
        val fullWord = e.candidates("zhonghuaren", PinyinEngine.CANDIDATE_LIMIT, null)
        println("mixed start [zhonghuaren] n=${fullWord.size} top7=${fullWord.take(7).joinToString("/") { it.text }}")
        assertTrue("zhonghuaren should not stop with empty candidates", fullWord.size >= 140)
        val prefixes = listOf(
            "zhonghuarenm",
            "zhonghuarenmg",
            "zhonghuarenmgon",
            "zhonghuarenmgongheg",
            "zhonghuarenmgonghegzhon",
            "zhonghuarenmgonghegzhongyangrenm"
        )
        for (raw in prefixes) {
            val list = e.candidates(raw, PinyinEngine.CANDIDATE_LIMIT, null)
            val top7 = list.take(7).map { it.text }
            assertTrue("$raw should not stop with empty candidates", list.isNotEmpty())
            assertTrue("$raw top should keep Chinese prefix: $top7", list.first().text.startsWith("中华"))
            if (raw == "zhonghuarenm") {
                // 才打 4 个字（zhong-hua-ren-m），首屏不要塞 7 字开头的“中华人民共和国”，优先“中华人”
                assertEquals("中华人", top7[0])
                assertTrue("overlong candidate should be demoted: $top7", top7.all { it.codePointCount(0, it.length) <= 4 })
            } else if (raw == "zhonghuarenmg" || raw == "zhonghuarenmgon") {
                assertEquals("中华人民", top7[0])
                assertTrue("overlong candidate should be demoted: $top7", top7.all { it.codePointCount(0, it.length) <= 5 })
            } else {
                assertTrue(
                    "$raw top should continue phrase: $top7",
                    list.first().text.startsWith("中华人民共和国")
                )
            }
        }
        val e2 = engine()
        e2.setFuzzy(FuzzyConfig(pingqiao = true, nasal = true))
        val full = e2.candidates("zhonghuarenmgonghegzhongyangrenmzhengfu", PinyinEngine.CANDIDATE_LIMIT, null)
        println("mixed fuzzy top7=${full.take(7).joinToString("/") { it.text }} n=${full.size}")
        assertEquals("中华人民共和国中央人民政府", full.first().text)
        assertTrue("fuzzy mixed list too small: ${full.size}", full.size >= 140)
    }

    @Test
    fun shortInputsStayWithinTypedLength() {
        val e = engine()
        // 用户偏好：打几个字就先出几个字，提示词框（候选条）不要比输入的字数还长。
        // 期望上限：zh/zho/zhon = 2 字；nhm = 3 字；zhonghuar = 3 字；zhonghuarenm = 4 字；zhonghuarenmg = 5 字。
        val limits = linkedMapOf(
            "zh" to 2, "zho" to 2, "zhon" to 2, "nh" to 2, "nhm" to 3,
            "zhonghuar" to 3, "zhonghuarenm" to 4, "zhonghuarenmg" to 5, "zhrm" to 4
        )
        for ((raw, maxLen) in limits) {
            val top7 = e.candidates(raw, PinyinEngine.CANDIDATE_LIMIT, null).take(7)
            println("shortLen [$raw] top7=${top7.joinToString("/") { it.text }}")
            assertEquals("$raw should keep 7 candidates", 7, top7.size)
            assertTrue(
                "$raw top7 should not exceed $maxLen chars: ${top7.map { it.text }}",
                top7.all { it.text.codePointCount(0, it.text.length) <= maxLen }
            )
        }
        val shortHua = e.candidates("zhonghuar", PinyinEngine.CANDIDATE_LIMIT, null).map { it.text }
        assertEquals("中华", shortHua[0])
        assertTrue("zhonghuar should not contain rare sentence: $shortHua", shortHua.take(14).none { it == "中哗然" })

        val shortRenM = e.candidates("zhonghuarenm", PinyinEngine.CANDIDATE_LIMIT, null).map { it.text }
        assertEquals("中华人", shortRenM[0])
        assertTrue("zhonghuarenm should not contain overlong sentence: $shortRenM", shortRenM.take(20).none { it == "中华人民共和国" || it == "中华人马" })

        val shortRenMG = e.candidates("zhonghuarenmg", PinyinEngine.CANDIDATE_LIMIT, null).map { it.text }
        assertEquals("中华人民", shortRenMG[0])

        // 全简拼与完整混合长串仍应把最常用整句排第一
        assertEquals(
            "中华人民共和国",
            e.candidates("zhrmghg", PinyinEngine.CANDIDATE_LIMIT, null).first().text
        )
        assertEquals(
            "中华人民共和国中央人民政府",
            e.candidates("zhonghuarenmgonghegzhongyangrenmzhengfu", PinyinEngine.CANDIDATE_LIMIT, null).first().text
        )

        // 用户首选记忆也不能突破字数上限（真机上历史学过的“中华人民”曾把 zhonghuar 的 4 字词顶回第 2 位）
        val (e2, user2) = engineWithUser()
        user2.setPreferred("zhonghuar", "中华人民")
        val guarded = e2.candidates("zhonghuar", PinyinEngine.CANDIDATE_LIMIT, null)
        val guardedTop7 = guarded.take(7).map { it.text }
        println("guarded zhonghuar top7=$guardedTop7")
        assertEquals("中华", guardedTop7[0])
        assertTrue("preferred overlong word must stay off first page: $guardedTop7",
            guardedTop7.all { it.codePointCount(0, it.length) <= 3 })
        assertTrue("preferred word should still exist later: ${guarded.size}", guarded.any { it.text == "中华人民" })
    }

    @Test
    fun blockedCandidateIsFilteredAndCanBeRestored() {
        val (e, user) = engineWithUser()
        val raw = "nihao"
        val before = e.candidates(raw, PinyinEngine.CANDIDATE_LIMIT, null)
        val first = before.first()
        assertTrue("before=${before.take(3)}", before.size > 3)
        user.addBlocked(first.text, first.key)
        val after = e.candidates(raw, PinyinEngine.CANDIDATE_LIMIT, null)
        println("blocked '${first.text}' key='${first.key}' -> after top=${after.take(3).map { it.text }}")
        assertTrue("blocked word must disappear", after.none { it.text == first.text })
        assertEquals("next candidate should move up", before[1].text, after.first().text)
        assertTrue("list should still be rich", after.size >= 140)
        assertTrue("no duplicates after filtering", after.size == after.map { it.text }.toSet().size)

        // 同一词只在被屏蔽的 key 下消失，不误伤其他 key 下的候选
        val other = before[1]
        val wrongKey = if (other.key == "not-the-key") "other-key" else "not-the-key"
        user.addBlocked(other.text, wrongKey)
        val notHurt = e.candidates(raw, PinyinEngine.CANDIDATE_LIMIT, null)
        assertTrue("blocking under another key must not hide candidate", notHurt.any { it.text == other.text })

        user.removeBlocked(first.text, first.key)
        val restored = e.candidates(raw, PinyinEngine.CANDIDATE_LIMIT, null)
        assertEquals("restore should bring preferred top back", first.text, restored.first().text)
        assertEquals(before.map { it.text }, restored.map { it.text })
    }

    @Test
    fun shortAndMediumInputsAreRich() {
        val e = engine()
        for (raw in listOf("w", "ni", "shi", "nihao", "nihaozhelis", "nihaozhe")) {
            val list = e.candidates(raw, PinyinEngine.CANDIDATE_LIMIT, null)
            println("[$raw] top14=${list.take(14).joinToString("/") { it.text }}")
            assertTrue("$raw too small: ${list.size}", list.size >= 140)
        }
        val w = e.candidates("w", PinyinEngine.CANDIDATE_LIMIT, null)
        assertTrue(w.first().text.isNotEmpty())
    }
}