package org.qosp.notes.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.room.Update
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.NoteEntity
import org.qosp.notes.data.model.NoteColor
import org.qosp.notes.data.model.NoteTagJoin
import org.qosp.notes.data.model.Reminder
import org.qosp.notes.data.model.Tag
import org.qosp.notes.data.sync.nodus.storage.NodusNoteText
import org.qosp.notes.data.sync.nodus.storage.NodusTextSchemaObject
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.SortMethod
import org.qosp.notes.preferences.SortMethod.CREATION_ASC
import org.qosp.notes.preferences.SortMethod.CREATION_DESC
import org.qosp.notes.preferences.SortMethod.MODIFIED_ASC
import org.qosp.notes.preferences.SortMethod.MODIFIED_DESC
import org.qosp.notes.preferences.SortMethod.TITLE_ASC
import org.qosp.notes.preferences.SortMethod.TITLE_DESC
import java.time.Instant

@Dao
interface NoteDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(note: NoteEntity): Long

    @Update
    suspend fun update(vararg notes: NoteEntity)

    @RawQuery
    suspend fun readTextEncoding(query: SupportSQLiteQuery): String

    suspend fun textEncoding(): String = readTextEncoding(SimpleSQLiteQuery("PRAGMA encoding"))

    @RawQuery
    suspend fun readNodusTextSchema(query: SupportSQLiteQuery): List<NodusTextSchemaObject>

    suspend fun checkNodusTextStorage() = NodusNoteText.requireSafeWholeRowWrite(textEncoding(), readNodusTextSchema(SimpleSQLiteQuery(NodusNoteText.SCHEMA_SQL)))

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertNodusRow(note: NoteEntity): Long

    @Transaction
    suspend fun insertNodusPreservingText(note: NoteEntity): Long {
        val original = NodusNoteText.encode(note.title, note.content)
        checkNodusTextStorage()
        val id = insertNodusRow(note)
        check(patchEditorText(id, original.title, original.content, note.modifiedDate) == 1)
        return id
    }

    @Transaction
    suspend fun updateNodusPreservingText(vararg notes: NoteEntity) {
        if (notes.isEmpty()) return
        val original = notes.map { NodusNoteText.encode(it.title, it.content) }
        checkNodusTextStorage()
        for (note in notes) check(note.id > 0 && getById(note.id).first() != null) { "editor_target_missing" }
        notes.zip(original).forEach { (note, text) ->
            update(note)
            check(patchEditorText(note.id, text.title, text.content, note.modifiedDate) == 1)
        }
    }

    // UTF-8 bytes avoid native bind_text16 consuming a leading source U+FEFF.
    // Caller must verify database encoding before CAST; NULL leaves a field unchanged.
    @Query(NodusNoteText.UPDATE_SQL)
    suspend fun patchEditorText(noteId: Long, title: ByteArray?, content: ByteArray?, modified: Long): Int

    // Reuse the database's existing NoteColor converter; never bind source fields.
    @Query("UPDATE notes SET color = :color, modifiedDate = :modified WHERE id = :noteId")
    suspend fun patchEditorColor(noteId: Long, color: NoteColor, modified: Long): Int

    @Query("SELECT isLocalOnly FROM notes WHERE id = :noteId")
    suspend fun editorLocalOnly(noteId: Long): Boolean?

    @Query("SELECT attachments FROM notes WHERE id = :noteId")
    suspend fun editorAttachmentJson(noteId: Long): String?

    // JSON is encoded/decoded with the existing DatabaseConverters in the repository.
    @Query("UPDATE notes SET attachments = :json, modifiedDate = :modified WHERE id = :noteId")
    suspend fun patchEditorAttachments(noteId: Long, json: String, modified: Long): Int

    @Query("UPDATE notes SET taskList = :json, modifiedDate = :modified WHERE id = :noteId")
    suspend fun patchEditorTasks(noteId: Long, json: String, modified: Long): Int

    @Query("UPDATE notes SET isList = :isList, modifiedDate = :modified WHERE id = :noteId")
    suspend fun patchEditorKind(noteId: Long, isList: Boolean, modified: Long): Int

    @Query("UPDATE notes SET isPinned = :pinned, modifiedDate = :modified WHERE id = :noteId")
    suspend fun patchActivityPin(noteId: Long, pinned: Boolean, modified: Long): Int

    @Query("UPDATE notes SET notebookId = :notebookId, modifiedDate = :modified WHERE id = :noteId")
    suspend fun patchActivityNotebook(noteId: Long, notebookId: Long?, modified: Long): Int

    // Device-only preference: deliberately does not modify the shared timestamp.
    @Query("UPDATE notes SET isCompactPreview = :compact WHERE id = :noteId")
    suspend fun patchActivityCompactPreview(noteId: Long, compact: Boolean): Int

    @Query("UPDATE notes SET isArchived = :archived, modifiedDate = :modified WHERE id = :noteId")
    suspend fun patchActivityArchive(noteId: Long, archived: Boolean, modified: Long): Int

    @Query("UPDATE notes SET isHidden = :hidden, modifiedDate = :modified WHERE id = :noteId")
    suspend fun patchActivityHidden(noteId: Long, hidden: Boolean, modified: Long): Int

    @Query("UPDATE notes SET isMarkdownEnabled = :enabled, modifiedDate = :modified WHERE id = :noteId")
    suspend fun patchActivityMarkdown(noteId: Long, enabled: Boolean, modified: Long): Int

    @Query("UPDATE notes SET screenAlwaysOn = :enabled WHERE id = :noteId")
    suspend fun patchActivityScreenAlwaysOn(noteId: Long, enabled: Boolean): Int

    @Query("UPDATE notes SET isLocalOnly = :localOnly WHERE id = :noteId")
    suspend fun patchNodusLocality(noteId: Long, localOnly: Boolean): Int

    @Query("UPDATE notes SET isDeleted = :deleted, deletionDate = :date WHERE id = :noteId")
    suspend fun patchNodusLifecycle(noteId: Long, deleted: Boolean, date: Long?): Int

    @Transaction
    @Query("UPDATE notes SET modifiedDate = :modified WHERE id = :id")
    suspend fun updateLastModified(id: Long, modified: Long = Instant.now().epochSecond)

    @Delete
    suspend fun delete(vararg notes: NoteEntity)

    @Query("DELETE FROM notes WHERE isDeleted = 1")
    suspend fun permanentlyDeleteNotesInBin()

    @Transaction
    @Query("SELECT * FROM notes WHERE id = :noteId")
    fun getById(noteId: Long): Flow<Note?>

    @Query(
        """
        UPDATE notes SET isDeleted = 1 WHERE id IN (
            SELECT localNoteId FROM cloud_ids
            WHERE remoteNoteId IS NOT NULL AND isDeletedLocally = 0 AND remoteNoteId NOT IN (:idsInUse)
            AND provider = :provider
        )"""
    )
    suspend fun moveRemotelyDeletedNotesToBin(idsInUse: List<Long>, provider: CloudService)

    @Transaction
    @RawQuery(
        observedEntities = [
            NoteEntity::class,
            Tag::class,
            Reminder::class,
            NoteTagJoin::class,
        ]
    )
    fun rawGetQuery(query: SimpleSQLiteQuery): Flow<List<Note>>

    fun getNonRemoteNotes(sortMethod: SortMethod, provider: CloudService): Flow<List<Note>> {
        val (column, order) = getOrderByMethod(sortMethod)
        return rawGetQuery(
            SimpleSQLiteQuery(
                """
                SELECT * FROM notes
                WHERE isDeleted = 0 AND isLocalOnly = 0
                AND id NOT IN (
                    SELECT localNoteId FROM cloud_ids
                    WHERE provider = '${provider.name}'
                )
                ORDER BY isPinned DESC, $column $order
            """
            )
        )
    }

    fun getDeleted(sortMethod: SortMethod): Flow<List<Note>> {
        val (column, order) = getOrderByMethod(sortMethod)
        return rawGetQuery(
            SimpleSQLiteQuery(
                """
                SELECT * FROM notes WHERE isDeleted = 1
                ORDER BY isPinned DESC, $column $order
            """
            )
        )
    }

    fun getArchived(sortMethod: SortMethod): Flow<List<Note>> {
        val (column, order) = getOrderByMethod(sortMethod)
        return rawGetQuery(
            SimpleSQLiteQuery(
                """
                SELECT * FROM notes WHERE isArchived = 1 AND isDeleted = 0
                ORDER BY isPinned DESC, $column $order
            """
            )
        )
    }

    fun getNonDeleted(sortMethod: SortMethod): Flow<List<Note>> {
        val (column, order) = getOrderByMethod(sortMethod)
        return rawGetQuery(
            SimpleSQLiteQuery(
                """
                SELECT * FROM notes WHERE isDeleted = 0
                ORDER BY isPinned DESC, $column $order
            """
            )
        )
    }

    fun getNonDeletedOrArchived(sortMethod: SortMethod): Flow<List<Note>> {
        val (column, order) = getOrderByMethod(sortMethod)
        return rawGetQuery(
            SimpleSQLiteQuery(
                """
                SELECT * FROM notes WHERE isArchived = 0 AND isDeleted = 0
                ORDER BY isPinned DESC, $column $order
            """
            )
        )
    }

    fun getAll(sortMethod: SortMethod): Flow<List<Note>> {
        val (column, order) = getOrderByMethod(sortMethod)
        return rawGetQuery(
            SimpleSQLiteQuery(
                """
                SELECT * FROM notes
                ORDER BY isPinned DESC, $column $order
            """
            )
        )
    }
    fun getAllBlankTitleNotes(): Flow<List<Note>> {
        return rawGetQuery(
            SimpleSQLiteQuery(
                """
                SELECT * FROM notes WHERE title IS NULL OR trim(title) = ''
                """
            )
        )
    }

    fun getByNotebook(notebookId: Long, sortMethod: SortMethod): Flow<List<Note>> {
        val (column, order) = getOrderByMethod(sortMethod)
        return rawGetQuery(
            SimpleSQLiteQuery(
                """
                SELECT * FROM notes WHERE isArchived = 0 AND isDeleted = 0 AND notebookId = $notebookId
                ORDER BY isPinned DESC, $column $order
            """
            )
        )
    }

    private fun getOrderByMethod(sortMethod: SortMethod): Pair<String, String> {
        val column = when (sortMethod) {
            TITLE_ASC, TITLE_DESC -> "title"
            CREATION_ASC, CREATION_DESC -> "creationDate"
            MODIFIED_ASC, MODIFIED_DESC -> "modifiedDate"
        }
        val order = when (sortMethod) {
            TITLE_ASC, CREATION_ASC, MODIFIED_ASC -> "ASC"
            TITLE_DESC, CREATION_DESC, MODIFIED_DESC -> "DESC"
        }
        return Pair(column, order)
    }

    fun getNotesWithoutNotebook(sortMethod: SortMethod): Flow<List<Note>> {
        val (column, order) = getOrderByMethod(sortMethod)
        return rawGetQuery(
            SimpleSQLiteQuery(
                """
                SELECT * FROM notes WHERE isArchived = 0 AND isDeleted = 0 AND notebookId IS NULL
                ORDER BY isPinned DESC, $column $order
            """
            )
        )
    }
}
