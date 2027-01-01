package app.kitty.band

import app.kitty.band.data.MINUTE
import app.kitty.band.data.heartRules
import org.junit.Assert.*
import org.junit.Test

class HeartRulesTest {
    private val now = 10 * MINUTE
    private val rest = (0..5).associate { now - it * MINUTE to 0 }

    @Test fun thresholdValuesAreInclusiveAndUnderTenIsUnworn() {
        for (rate in listOf(0, 9, 46, 119)) assertTrue(heartRules(rate, now, rest, false).isEmpty())
        for (rate in listOf(10, 45)) assertEquals(listOf("rest_low"), heartRules(rate, now, rest, false))
        assertEquals(listOf("rest_high"), heartRules(120, now, rest, false))
        assertEquals(listOf("sleep_high"), heartRules(100, now, emptyMap(), true))
        assertTrue(heartRules(99, now, rest, true).isEmpty())
        assertEquals(setOf("rest_high", "sleep_high"), heartRules(120, now, rest, true).toSet())
    }

    @Test fun allSixMinutesMustBePresentAndZero() {
        for (time in rest.keys) {
            assertTrue(heartRules(120, now, rest - time, false).isEmpty())
            assertTrue(heartRules(45, now, rest + (time to null), false).isEmpty())
            assertTrue(heartRules(120, now, rest + (time to 1), false).isEmpty())
        }
        assertEquals(listOf("rest_low"), heartRules(45, now + 59_999, rest + (now - 6 * MINUTE to 1), false))
    }
}
