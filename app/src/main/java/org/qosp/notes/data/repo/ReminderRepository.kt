package org.qosp.notes.data.repo

import kotlinx.coroutines.flow.Flow
import org.qosp.notes.data.dao.ReminderDao
import org.qosp.notes.data.model.Reminder

class ReminderRepository(private val reminderDao: ReminderDao, private val nodus: org.qosp.notes.data.sync.nodus.integration.NodusAppBridge? = null) {

    private suspend fun <T> capture(removal: Boolean = false, scope: org.qosp.notes.data.sync.nodus.integration.NodusMutationScope = org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Full, block: suspend () -> T): T = nodus?.mutate(userReminderRemoval=removal,scope=scope,block=block) ?: block()

    fun getAll(): Flow<List<Reminder>> {
        return reminderDao.getAll()
    }

    fun getByNoteId(noteId: Long): Flow<List<Reminder>> {
        return reminderDao.getByNoteId(noteId)
    }

    fun getById(reminderId: Long): Flow<Reminder?> {
        return reminderDao.getById(reminderId)
    }

    suspend fun insert(reminder: Reminder): Long {
        return capture(scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=setOf(reminder.noteId))) { reminderDao.insert(reminder) }
    }

    suspend fun update(vararg reminders: Reminder) {
        capture(scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=reminders.map { it.noteId }.toSet())) { reminderDao.update(*reminders) }
    }

    suspend fun deleteById(id: Long) {
        capture(true, scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(reminderId=id)) { reminderDao.deleteById(id) }
    }

    suspend fun consumeById(id: Long) { reminderDao.deleteById(id) }

    suspend fun deleteByNoteId(noteId: Long) {
        capture(true, scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=setOf(noteId))) { reminderDao.deleteByNoteId(noteId) }
    }

    suspend fun copyReminders(fromNoteId: Long, toNoteId: Long) {
        capture(scope=org.qosp.notes.data.sync.nodus.integration.NodusMutationScope.Entities(noteIds=setOf(toNoteId))) { reminderDao.copyReminders(fromNoteId, toNoteId) }
    }
}
