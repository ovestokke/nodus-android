package org.qosp.notes.ui.main

import androidx.lifecycle.viewModelScope
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.Reminder
import org.qosp.notes.data.model.Tag
import org.qosp.notes.data.repo.NoteRepository
import org.qosp.notes.data.sync.nodus.integration.MemoryPreferences
import org.qosp.notes.preferences.PreferenceRepository
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class MainFiltersTest {
    @Test fun allNotesIncludesStandaloneNotesAndFiltersUseReminderIntentAndExactLabelId(): Unit = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val source = MutableStateFlow(listOf(
            Note(id = 1, title = "Standalone", tags = listOf(Tag("Reading", 11))),
            Note(id = 2, title = "Reading", notebookId = 4, tags = listOf(Tag("Reading", 22)),
                reminders = listOf(Reminder("Read", 2, 100))),
        ))
        val repository = mockk<NoteRepository>()
        every { repository.getNonDeletedOrArchived(any()) } returns source
        val model = MainViewModel(repository, mockk(), PreferenceRepository(MemoryPreferences(), mockk(relaxed = true)), mockk(relaxed = true))
        suspend fun ids(expected: List<Long>) = assertEquals(expected, withTimeout(5000) {
            model.data.first { it.notes.map(Note::id) == expected }.notes.map(Note::id)
        })
        try {
            model.initialize(null)
            ids(listOf(1, 2))
            model.initialize(null, remindersOnly = true)
            ids(listOf(2))
            model.initialize(null, tagId = 11)
            ids(listOf(1))
            source.value = source.value.map { it.copy(tags = it.tags.map { tag -> tag.copy(name = "Renamed") }) }
            withTimeout(5000) { model.data.first { it.notes.singleOrNull()?.tags?.singleOrNull()?.name == "Renamed" } }
            ids(listOf(1))
            model.initialize(null)
            ids(listOf(1, 2))
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }
}
