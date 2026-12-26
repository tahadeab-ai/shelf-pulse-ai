package com.shelfpulse.ai.ui.theme

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ShelfPulseThemeStorageTest {
    private class Fake(var cached: String?) {
        val writes = mutableListOf<String?>()
        var accepts = false
        fun read(): String? = cached
        fun commit(raw: String?): Boolean {
            writes += raw
            cached = raw // SharedPreferences changes memory even if the disk write fails.
            return accepts
        }
    }

    @Test fun failureRestoresExactOriginalEvenIfRollbackCommitAlsoFails() = runBlocking {
        val tx = ShelfPulseThemePreferenceTransaction()
        val prefs = Fake("system")
        assertFalse(tx.save(ShelfPulseThemeMode.LIGHT, prefs::read, prefs::commit))
        assertEquals(listOf("light", "system"), prefs.writes)
        assertEquals("system", prefs.cached)
        assertEquals(ShelfPulseThemeMode.SYSTEM, tx.read(prefs::read))
    }

    @Test fun failedFirstSaveRemovesOriginallyAbsentKeyRatherThanWritingDark() = runBlocking {
        val tx = ShelfPulseThemePreferenceTransaction()
        val prefs = Fake(null)
        assertFalse(tx.save(ShelfPulseThemeMode.LIGHT, prefs::read, prefs::commit))
        assertEquals(listOf("light", null), prefs.writes)
        assertNull(prefs.cached)
        assertEquals(ShelfPulseThemeMode.DARK, tx.read(prefs::read))
    }

    @Test fun failurePreservesUnknownOriginalStringAndSuccessfulRetryCommitsNewMode() = runBlocking {
        val tx = ShelfPulseThemePreferenceTransaction()
        val prefs = Fake("future_value")
        assertFalse(tx.save(ShelfPulseThemeMode.SYSTEM, prefs::read, prefs::commit))
        assertEquals("future_value", prefs.cached)
        assertEquals(ShelfPulseThemeMode.DARK, tx.read(prefs::read))
        prefs.accepts = true
        assertTrue(tx.save(ShelfPulseThemeMode.LIGHT, prefs::read, prefs::commit))
        assertEquals("light", prefs.cached)
        assertEquals(ShelfPulseThemeMode.LIGHT, tx.read(prefs::read))
    }

    @Test fun unreadableOriginalDoesNotMutatePreference() = runBlocking {
        val tx = ShelfPulseThemePreferenceTransaction()
        var writes = 0
        assertFalse(tx.save(ShelfPulseThemeMode.LIGHT,
            readRaw = { throw ClassCastException("wrong original type") },
            commitRaw = { writes++; true }))
        assertEquals(0, writes)
    }

    @Test fun throwingRollbackCannotExposeRejectedCachedValue() = runBlocking {
        val tx = ShelfPulseThemePreferenceTransaction()
        val prefs = Fake("system")
        assertFalse(tx.save(ShelfPulseThemeMode.LIGHT, prefs::read) { raw ->
            if (raw == "system") throw IllegalStateException("restore failed")
            prefs.commit(raw)
        })
        assertEquals("light", prefs.cached)
        assertEquals(ShelfPulseThemeMode.SYSTEM, tx.read(prefs::read))
        prefs.accepts = true
        assertTrue(tx.save(ShelfPulseThemeMode.DARK, prefs::read, prefs::commit))
        assertEquals(ShelfPulseThemeMode.DARK, tx.read(prefs::read))
    }

    @Test fun recreatedReaderSeesPriorModeDuringFailedCommit() = runBlocking {
        val tx = ShelfPulseThemePreferenceTransaction()
        val prefs = Fake("system")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writing = async(Dispatchers.Default) {
            tx.save(ShelfPulseThemeMode.LIGHT, prefs::read) { raw ->
                val ok = prefs.commit(raw)
                if (raw == "light") {
                    started.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                ok
            }
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals("light", prefs.cached)
            assertEquals(ShelfPulseThemeMode.SYSTEM, tx.read(prefs::read))
        } finally {
            release.countDown()
        }
        assertFalse(writing.await())
        assertEquals("system", prefs.cached)
        assertEquals(ShelfPulseThemeMode.SYSTEM, tx.read(prefs::read))
    }
}
