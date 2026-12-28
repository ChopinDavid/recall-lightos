package com.dvdutch.recall.engine

import anki.scheduler.SchedulingState

/**
 * Whether [now] is the card state [before] with nothing changed but the time since the card
 * was last answered, which must not have gone down: a card answered again in between has
 * less of it, even if every other number happens to come out the same.
 */
internal fun onlyTimePassed(before: SchedulingState, now: SchedulingState): Boolean {
    if (withoutElapsed(before) != withoutElapsed(now)) return false
    return elapsed(before).zip(elapsed(now)).all { (then, since) -> since >= then }
}

/** The normal state inside [state]: its own, or the one a filtered deck will return it to. */
private fun normalOf(state: SchedulingState): SchedulingState.Normal =
    if (state.hasFiltered()) state.filtered.rescheduling.originalState else state.normal

/** The times since the last answer that [state] counts (days as a review, seconds in steps). */
private fun elapsed(state: SchedulingState): List<Int> {
    val normal = normalOf(state)
    return listOf(
        normal.review.elapsedDays,
        normal.learning.elapsedSecs,
        normal.relearning.review.elapsedDays,
        normal.relearning.learning.elapsedSecs,
    )
}

/** [state] with those times, and the custom data rslib only sends with queued cards, blanked. */
private fun withoutElapsed(state: SchedulingState): SchedulingState {
    val normal = blankElapsed(normalOf(state))
    val out = state.toBuilder().clearCustomData()
    if (!state.hasFiltered()) return out.setNormal(normal).build()
    if (!state.filtered.hasRescheduling()) return out.build()
    val rescheduling = state.filtered.rescheduling.toBuilder().setOriginalState(normal)
    return out.setFiltered(state.filtered.toBuilder().setRescheduling(rescheduling)).build()
}

private fun blankElapsed(normal: SchedulingState.Normal): SchedulingState.Normal {
    fun blank(review: SchedulingState.Review) = review.toBuilder().setElapsedDays(0).build()
    fun blank(learning: SchedulingState.Learning) = learning.toBuilder().setElapsedSecs(0).build()
    val out = normal.toBuilder()
    when {
        normal.hasReview() -> out.setReview(blank(normal.review))
        normal.hasLearning() -> out.setLearning(blank(normal.learning))
        normal.hasRelearning() -> out.setRelearning(
            normal.relearning.toBuilder()
                .setReview(blank(normal.relearning.review))
                .setLearning(blank(normal.relearning.learning)),
        )
    }
    return out.build()
}
