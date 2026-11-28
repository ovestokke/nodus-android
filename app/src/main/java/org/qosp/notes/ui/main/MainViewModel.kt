package org.qosp.notes.ui.main

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.qosp.notes.R
import org.qosp.notes.data.repo.NoteRepository
import org.qosp.notes.data.repo.NotebookRepository
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.preferences.PreferenceRepository
import org.qosp.notes.preferences.SortMethod
import org.qosp.notes.ui.common.AbstractNotesViewModel

class MainViewModel(
    private val noteRepository: NoteRepository,
    private val notebookRepository: NotebookRepository,
    preferenceRepository: PreferenceRepository,
    backendProvider: BackendProvider,
) : AbstractNotesViewModel(preferenceRepository, backendProvider) {

    private data class Filter(val notebookId: Long?, val remindersOnly: Boolean, val tagId: Long?)
    private val filter = MutableStateFlow(Filter(null, false, null))

    override val provideNotes = { sortMethod: SortMethod ->
        filter.flatMapLatest { scope ->
            when (val id = scope.notebookId) {
                null -> noteRepository.getNonDeletedOrArchived(sortMethod)
                R.id.nav_default_notebook.toLong() -> noteRepository.getNotesWithoutNotebook(sortMethod)
                else -> noteRepository.getByNotebook(id, sortMethod)
            }.map { notes ->
                notes.filter { note ->
                    (!scope.remindersOnly || note.reminders.isNotEmpty()) &&
                        (scope.tagId == null || note.tags.any { it.id == scope.tagId })
                }
            }
        }
    }

    suspend fun notebookExists(notebookId: Long) = notebookRepository.getById(notebookId).firstOrNull() != null

    fun initialize(notebookId: Long?, remindersOnly: Boolean = false, tagId: Long? = null) {
        viewModelScope.launch { filter.emit(Filter(notebookId, remindersOnly, tagId)) }
    }
}
