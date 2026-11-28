package org.qosp.notes.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.R
import org.qosp.notes.ui.ActivityViewModel.PermanentDeleteResult
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class PermanentDeleteResultMessageTest {
    private val resources get() = RuntimeEnvironment.getApplication().resources

    @Test fun partialDeletionWithPendingReminderCleanupShowsBothWarnings() {
        val result = PermanentDeleteResult(deleted = 2, kept = 1, reminderCleanupPending = true)
        val original = result.copy()
        assertEquals(
            resources.getString(R.string.nodus_delete_some_kept) + " " +
                resources.getString(R.string.nodus_delete_reminders_pending),
            permanentDeleteResultMessage(resources, result),
        )
        assertEquals(original, result)
    }

    @Test fun keptOnlyMessageIsUnchanged() {
        assertEquals(resources.getString(R.string.nodus_delete_some_kept),
            permanentDeleteResultMessage(resources, PermanentDeleteResult(2, 1, false)))
    }

    @Test fun pendingOnlyMessageIsUnchanged() {
        assertEquals(resources.getString(R.string.nodus_delete_reminders_pending),
            permanentDeleteResultMessage(resources, PermanentDeleteResult(2, 0, true)))
    }

    @Test fun singleDeletionSuccessMessageIsUnchanged() {
        assertEquals(resources.getString(R.string.indicator_deleted_note_permanently),
            permanentDeleteResultMessage(resources, PermanentDeleteResult(1, 0, false)))
    }

    @Test fun multipleDeletionSuccessMessageIsUnchanged() {
        assertEquals(resources.getString(R.string.indicator_deleted_notes_permanently),
            permanentDeleteResultMessage(resources, PermanentDeleteResult(2, 0, false)))
    }

    @Test fun allKeptDoesNotClaimAnyDeletion() {
        assertEquals(resources.getString(R.string.nodus_delete_some_kept),
            permanentDeleteResultMessage(resources, PermanentDeleteResult(0, 3, false)))
    }
}
