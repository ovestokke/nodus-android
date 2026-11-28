package org.qosp.notes.data.sync.nodus.integration

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.Notebook
import org.qosp.notes.data.model.Tag

/** Local journal metadata only; never HTTP input or credential authority. */
@Serializable
internal data class LocalNoteLifetime(
    val noteId: Long,
    val mappingId: String? = null,
    val wireId: String? = null,
    val localKey: String? = null,
    val enrollmentKey: String? = null,
) {
    init {
        require(noteId > 0)
        require(listOf(mappingId,wireId,localKey).all { it == null } || listOf(mappingId,wireId,localKey).all { !it.isNullOrBlank() })
        require(enrollmentKey == null || (enrollmentKey == localKey && enrollmentKey.startsWith("enrollment:")))
    }
}

@Serializable
internal data class LocalGraph(
    val notes: List<Note>, val tags: List<Tag>, val notebooks: List<Notebook>,
    val version: Int = 1, val lifetimes: List<LocalNoteLifetime> = emptyList(),
) {
    init {
        require(version in 1..2) { "unsupported_local_graph_version" }
        if (version == 1) require(lifetimes.isEmpty())
        else {
            require(notes.map { it.id }.distinct().size == notes.size)
            require(lifetimes.map { it.noteId }.distinct().size == lifetimes.size)
            require(lifetimes.map { it.noteId }.toSet() == notes.map { it.id }.toSet())
            require(notes.filter { it.isLocalOnly }.all { note -> lifetimes.single { it.noteId == note.id }.mappingId == null })
        }
    }
    fun lifetime(noteId: Long): LocalNoteLifetime? = lifetimes.singleOrNull { it.noteId == noteId }
}

internal val localJson = Json { encodeDefaults = true; ignoreUnknownKeys = false }
