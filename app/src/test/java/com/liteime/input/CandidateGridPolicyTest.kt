package com.liteime.input

import org.junit.Assert.assertEquals
import org.junit.Test

class CandidateGridPolicyTest {

    @Test
    fun pageCountMatchesFixedGrid() {
        assertEquals(0, CandidateGridPolicy.pageCount(0))
        assertEquals(0, CandidateGridPolicy.pageCount(-5))
        assertEquals(1, CandidateGridPolicy.pageCount(1))
        assertEquals(1, CandidateGridPolicy.pageCount(20))
        assertEquals(2, CandidateGridPolicy.pageCount(21))
        assertEquals(2, CandidateGridPolicy.pageCount(40))
        assertEquals(11, CandidateGridPolicy.pageCount(210))
        assertEquals(20, CandidateGridPolicy.PAGE_SIZE)
    }

    @Test
    fun clampPageHandlesBoundaries() {
        assertEquals(0, CandidateGridPolicy.clampPage(0, 0))
        assertEquals(0, CandidateGridPolicy.clampPage(5, 0))
        assertEquals(0, CandidateGridPolicy.clampPage(-3, 210))
        assertEquals(0, CandidateGridPolicy.clampPage(0, 210))
        assertEquals(10, CandidateGridPolicy.clampPage(99, 210))
        assertEquals(1, CandidateGridPolicy.clampPage(1, 21))
        assertEquals(1, CandidateGridPolicy.clampPage(1, 40))
    }

    @Test
    fun pageStartAndEndCoverAllItemsWithoutOverlap() {
        val total = 45
        assertEquals(0, CandidateGridPolicy.pageStart(0, total))
        assertEquals(20, CandidateGridPolicy.pageEnd(0, total))
        assertEquals(20, CandidateGridPolicy.pageStart(1, total))
        assertEquals(40, CandidateGridPolicy.pageEnd(1, total))
        assertEquals(40, CandidateGridPolicy.pageStart(2, total))
        assertEquals(45, CandidateGridPolicy.pageEnd(2, total))
        assertEquals(45, CandidateGridPolicy.pageEnd(99, total))
        assertEquals(0, CandidateGridPolicy.pageStart(0, 0))
        assertEquals(0, CandidateGridPolicy.pageEnd(0, 0))
    }

    @Test
    fun lastPageOfMaximumCandidatePoolHoldsTenItems() {
        val total = 210
        assertEquals(11, CandidateGridPolicy.pageCount(total))
        assertEquals(200, CandidateGridPolicy.pageStart(10, total))
        assertEquals(210, CandidateGridPolicy.pageEnd(10, total))
        assertEquals(10, CandidateGridPolicy.pageEnd(10, total) - CandidateGridPolicy.pageStart(10, total))
    }
}
