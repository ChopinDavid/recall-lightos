package com.dvdutch.recall.ui

import com.dvdutch.recall.api.Leech
import kotlin.test.Test
import kotlin.test.assertEquals

/** [leechNotice]: what the study screen says after a grade made its card a leech. */
class LeechNoticeTest {

    @Test
    fun `a tagged leech says it was a leech`() {
        assertEquals("last card was a leech", leechNotice(Leech.TAGGED))
    }

    @Test
    fun `a suspended leech says it was suspended too`() {
        assertEquals("last card was a leech and has been suspended", leechNotice(Leech.SUSPENDED))
    }
}
