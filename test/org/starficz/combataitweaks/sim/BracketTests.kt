package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.plan.Bracket
import org.starficz.combataitweaks.sim.model.*

// Unit tests for v3's retreat-time search (docs/v3-design.md §7.4).

internal fun bracketTests() {
    // the design's example: advancing overloads at 10 s -> 5 -> safe -> 7.5 -> trouble -> 6.25 -> safe -> settled
    run {
        val b = Bracket()
        check(b.next() >= NEVER, "bracket: no evidence -> try advancing all along")
        b.update(NEVER, 10f)
        near(b.next(), 5f, 1e-4f, "bracket: trouble at 10 s advancing -> retreat halfway, at 5")
        near(b.published(), 0f, 1e-4f, "bracket: only a failing time known -> retreat now")
        b.update(5f, -1f)
        near(b.next(), 7.5f, 1e-4f, "bracket: 5 safe -> try 7.5")
        near(b.published(), 5f, 1e-4f, "bracket: publishes the latest safe")
        b.update(7.5f, 9f)
        near(b.next(), 6.25f, 1e-4f, "bracket: 7.5 fails -> try 6.25")
        b.update(6.25f, -1f)
        check(b.settled(), "bracket: 6.25 vs 7.5 is within 25% -> settled") { b.toString() }
        near(b.next(), 6.25f, 1e-4f, "bracket: settled -> keeps the latest safe")
    }

    // nothing goes wrong advancing: advance
    run {
        val b = Bracket()
        b.update(NEVER, -1f)
        check(b.settled() && b.published() >= NEVER, "bracket: advancing is fine -> never retreat") { b.toString() }
    }

    // retreating now still ends in trouble: unsaveable, retreat now
    run {
        val b = Bracket()
        b.update(NEVER, 1f)
        b.update(0.5f, 2f)
        near(b.next(), 0.25f, 1e-4f, "bracket: failing 0.5 -> try 0.25")
        b.update(0.2f, 3f)
        check(b.unsaveable && b.published() == 0f, "bracket: a try under 0.25 s in trouble -> unsaveable") { b.toString() }
        b.shift(0.1f)
        check(!b.unsaveable, "bracket: a new snapshot clears unsaveable (re-tested)")
        // the verdict carries: retreat now until re-tested, and the re-test tries retreating now first
        check(b.carried && b.published() == 0f && b.validation() == 0f, "bracket: unsaveable carries to the next snapshot") { b.toString() }
        b.update(0f, 0.5f)
        check(b.unsaveable && b.settled(), "bracket: re-tested at 0, still trouble -> unsaveable in one sim") { b.toString() }
        b.shift(0.1f)
        b.update(0f, -1f)
        check(!b.carried && !b.unsaveable && b.safe == 0f && b.next() >= NEVER, "bracket: retreating now is fine again -> search later times") { b.toString() }
    }

    // a safe time whose failing evidence aged out isn't settled: the next try is advancing all horizon (2026-11-19: it
    // used to stay "settled" and shift down to 0, ordering a retreat with nothing predicted)
    run {
        val b = Bracket(maxAge = 1.5f)
        b.update(NEVER, 3.1f)
        b.update(2.6f, -1f)
        b.shift(1.6f)
        check(b.fail == Bracket.NONE && b.safe < NEVER, "bracket: the failing time aged out, the safe time stays") { b.toString() }
        check(!b.settled() && b.validation() >= NEVER, "bracket: an old safe time with nothing failing re-tests advancing") { b.toString() }
    }

    // warm start: times move closer; old evidence expires so a retreat time can move later again
    run {
        val b = Bracket(maxAge = 1.5f)
        b.update(NEVER, 8f)
        b.update(4f, -1f)
        b.shift(1f)
        near(b.safe, 3f, 1e-4f, "bracket: shift moves the safe time closer")
        near(b.fail, 7f, 1e-4f, "bracket: shift moves the failing time closer")
        b.shift(1f)
        check(b.safe == Bracket.NONE && b.fail == Bracket.NONE, "bracket: evidence older than 1.5 s expires") { b.toString() }
        check(b.next() >= NEVER, "bracket: after expiry it probes advancing again")
    }

    // a contradiction (others moved): the newer evidence wins
    run {
        val b = Bracket()
        b.update(NEVER, 6f)
        b.update(3f, -1f)
        b.update(2f, 4f)
        check(b.safe == Bracket.NONE && b.fail == 2f, "bracket: an earlier try failing drops the older safe time") { b.toString() }
    }
}
