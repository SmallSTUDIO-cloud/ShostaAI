package ai.shosta.app.data.archive

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Regression tests for [TranscriptDb.switchToSealedSession].
 *
 * History (December 2026): switching to an archived chat sealed the CURRENT
 * live chat into the archive BEFORE checking that the target batch exists.
 * A stale / double-tapped / already-restored drawer entry therefore swept
 * the user's live conversation into the archive while the UI reported
 * "That archived chat is empty." - silent data loss from the user's point
 * of view. The switch is now pre-flighted and transactional; these tests
 * pin both properties.
 *
 * One @Test method on purpose: the TranscriptDb singleton is process-wide,
 * and this keeps the scenario deterministic regardless of sandbox reuse.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TranscriptDbHistoryTest {

    @Test
    fun switchToSealedSession_missingTargetKeepsLiveChat_existingTargetSwitchesCleanly() {
        val app: Application = RuntimeEnvironment.getApplication()
        val db = TranscriptDb.get(app)
        val marker = "anchor-test-${System.nanoTime()}"

        // Clean slate: seal whatever a previous run in this JVM left live.
        db.sealLiveSession()

        // Seed a historical batch ("the old chat").
        db.insertMessage("USER", "$marker-old-user", true)
        db.insertMessage("ASSISTANT", "$marker-old-assistant", true)
        assertEquals(2, db.sealLiveSession())
        val batch = db.listSealedSessions().firstOrNull { it.title.startsWith(marker) }
        assertTrue("seeded batch not found in sealed sessions", batch != null)
        val sealedMs = batch!!.sealedMs

        // The user is now mid-conversation in a new live chat.
        db.insertMessage("USER", "$marker-live-user", true)

        // 1) Switch to a batch that does not exist: the live chat must be
        //    left completely untouched and the real batch stays sealed.
        val moved = db.switchToSealedSession(sealedMs + 999_999_999L)
        assertEquals(0, moved)
        val liveAfterBogus = db.loadLiveMessages().map { it.text }
        assertTrue(
            "live chat was swept into the archive by a switch to a missing batch",
            liveAfterBogus.contains("$marker-live-user"),
        )
        assertTrue(
            "the target batch lost its sealed status after a no-op switch",
            db.listSealedSessions().any { it.sealedMs == sealedMs },
        )

        // 2) Switch to the real batch: the current chat is sealed into
        //    history and the chosen batch becomes the live view again.
        val moved2 = db.switchToSealedSession(sealedMs)
        assertEquals(2, moved2)
        val liveTexts = db.loadLiveMessages().map { it.text }
        assertTrue(liveTexts.contains("$marker-old-user"))
        assertTrue(liveTexts.contains("$marker-old-assistant"))
        assertFalse(liveTexts.contains("$marker-live-user"))
        // The chat that was live during the switch must now be archived.
        assertTrue(db.listSealedSessions().any { it.title.startsWith("$marker-live-user") })

        // Hygiene: leave nothing live behind for the next run in this JVM.
        db.sealLiveSession()
    }
}
