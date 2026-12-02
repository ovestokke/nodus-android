package org.qosp.notes.data.sync.nodus.integration

import android.util.AtomicFile
import androidx.room.Room
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.NoteTask
import org.qosp.notes.data.model.Notebook
import org.qosp.notes.data.model.Tag
import org.qosp.notes.data.repo.NoteRepositoryImpl
import org.qosp.notes.data.repo.NotebookRepository
import org.qosp.notes.data.repo.TagRepository
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.nodus.ConflictState
import org.qosp.notes.data.sync.nodus.NodusConfiguration
import org.qosp.notes.data.sync.nodus.NodusConfigurationStore
import org.qosp.notes.data.sync.nodus.NodusFixtures
import org.qosp.notes.data.sync.nodus.NodusJson
import org.qosp.notes.data.sync.nodus.NodusOrigin
import org.qosp.notes.data.sync.nodus.V2Conflict
import org.qosp.notes.data.sync.nodus.V2EditNote
import org.qosp.notes.data.sync.nodus.V2Note
import org.qosp.notes.data.sync.nodus.V2Proposal
import org.qosp.notes.data.sync.nodus.WireField
import org.qosp.notes.data.sync.nodus.engine.FakeNodusTransport
import org.qosp.notes.data.sync.nodus.engine.NodusAttachments
import org.qosp.notes.data.sync.nodus.engine.NodusBinaryTransport
import org.qosp.notes.data.sync.nodus.engine.NodusByteStore
import org.qosp.notes.data.sync.nodus.engine.NodusDownload
import org.qosp.notes.data.sync.nodus.engine.NodusHttpResult
import org.qosp.notes.data.sync.nodus.engine.NodusProjection
import org.qosp.notes.data.sync.nodus.engine.decodeDraft
import org.qosp.notes.data.sync.nodus.engine.wireString
import org.qosp.notes.data.sync.nodus.storage.NodusBlobTransfer
import org.qosp.notes.data.sync.nodus.storage.NodusConnection
import org.qosp.notes.data.sync.nodus.storage.NodusConflictRecord
import org.qosp.notes.data.sync.nodus.storage.NodusEvidence
import org.qosp.notes.data.sync.nodus.storage.NodusEvidenceKind
import org.qosp.notes.data.sync.nodus.storage.NodusLocalCapture
import org.qosp.notes.data.sync.nodus.storage.NodusMapping
import org.qosp.notes.data.sync.nodus.storage.NodusOutboxState
import org.qosp.notes.data.sync.nodus.storage.NodusReadiness
import org.qosp.notes.data.sync.nodus.storage.NodusResourceType
import org.qosp.notes.data.sync.nodus.storage.NodusStream
import org.qosp.notes.di.SyncScope
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.PreferenceRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class NodusCapturePruningAndDeltaTest {
    private lateinit var db: AppDatabase
    private lateinit var directory: File
    private lateinit var bridge: NodusAppBridge
    private lateinit var notes: NoteRepositoryImpl
    private lateinit var tags: TagRepository
    private lateinit var books: NotebookRepository
    private lateinit var config: NodusConfiguration
    private lateinit var bytes: NodusByteStore
    private lateinit var scope: CoroutineScope
    private val executedSql = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val transport = FakeNodusTransport()
    private val binary = object : NodusBinaryTransport {
        override suspend fun upload(configuration: NodusConfiguration, operation: org.qosp.notes.data.sync.nodus.storage.NodusOutbox, source: File): NodusHttpResult = error("unexpected network")
        override suspend fun download(configuration: NodusConfiguration, blobId: String): NodusDownload = error("unexpected network")
    }
    private val dao get() = db.nodusDao

    private fun compiler() = NodusCaptureCompiler(db, bridge, NodusAttachments(db, "c", { config }, bytes, transport, binary))
    private suspend fun note(id: Long) = requireNotNull(db.noteDao.getById(id).first())
    private fun legacyV1(graph: LocalGraph): String =
        localJson.encodeToString(JsonObject(localJson.encodeToJsonElement(graph).jsonObject.filterKeys { it != "lifetimes" }))

    @Before
    fun setup(): Unit = runBlocking {
        directory = Files.createTempDirectory("nodus-capture-delta").toFile()
        config = NodusConfiguration(NodusOrigin.parse("https://notes.example"), "synthetic", "epoch", "device")
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val backend = mockk<BackendProvider>(relaxed = true).also { every { it.isSyncing } returns false }
        bytes = NodusByteStore(File(directory, "bytes"), publish = { from, to -> Files.createLink(to.toPath(), from.toPath()); Unit }, syncDirectory = {})
        db = Room.databaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java, File(directory, "journal.db").path)
            .allowMainThreadQueries()
            .setQueryCallback({ sqlQuery, _ -> executedSql += sqlQuery }, { it.run() })
            .build()
        bridge = NodusAppBridge(db) { config }
        notes = NoteRepositoryImpl(db.noteDao, db.idMappingDao, db.reminderDao, backend, mockk(relaxed = true), mockk(relaxed = true), SyncScope(scope), mockk(relaxed = true), bridge)
        tags = TagRepository(db.tagDao, db.noteTagDao, notes, SyncScope(scope), bridge)
        books = NotebookRepository(db.notebookDao, notes, bridge)
        dao.createConnection(NodusConnection("c", config.origin.toString(), "owner", "device", "epoch", realmId = "realm-fixture"))
        bridge.activate("c")
    }

    @After
    fun close() {
        scope.cancel()
        db.close()
        directory.deleteRecursively()
    }

    @Test
    fun mutateStoresOnlyChangedEntitiesAndCoalescesPerAffectedNote(): Unit = runBlocking {
        val bookA = books.insert(Notebook("book-a"))
        val bookB = books.insert(Notebook("book-b"))
        val tagA = tags.insert(Tag("tag-a"))
        val tagB = tags.insert(Tag("tag-b"))
        val untouched = notes.insertNote(Note(title = "untouched", content = "big ".repeat(200), notebookId = bookB))
        tags.addTagToNote(tagB, untouched, shouldSync = false)
        val target = notes.insertNote(Note(title = "target", content = "v0", notebookId = bookA))
        tags.addTagToNote(tagA, target, shouldSync = false)
        compiler().compile(100)

        val beforeCount = dao.captures("c").size
        notes.patchEditorText(target, title = "target-v1", content = "v1")
        notes.patchEditorText(target, title = "target-v2", content = "v2")

        assertEquals(beforeCount + 1, dao.captures("c").size)
        val coalesced = requireNotNull(dao.latestCapture("c"))
        val beforeGraph = localJson.decodeFromString<LocalGraph>(coalesced.beforeBody)
        val afterGraph = localJson.decodeFromString<LocalGraph>(coalesced.afterBody)

        assertEquals(listOf(target), beforeGraph.notes.map { it.id })
        assertEquals(listOf(target), afterGraph.notes.map { it.id })
        assertEquals(listOf(tagA), afterGraph.tags.map { it.id })
        assertEquals(listOf(bookA), afterGraph.notebooks.map { it.id })
        assertFalse(coalesced.beforeBody.contains("untouched"))
        assertFalse(coalesced.afterBody.contains("untouched"))
        assertEquals("target", beforeGraph.notes.single().title)
        assertEquals("target-v2", afterGraph.notes.single().title)

        // Editing a different note appends a separate delta capture containing only that note.
        notes.patchEditorText(untouched, title = "untouched-v2")
        assertEquals(beforeCount + 2, dao.captures("c").size)
        val second = requireNotNull(dao.latestCapture("c"))
        assertEquals(listOf(untouched), localJson.decodeFromString<LocalGraph>(second.afterBody).notes.map { it.id })
        assertFalse(second.afterBody.contains("target-v2"))

        compiler().compile(100)
        assertTrue(dao.captures("c").all { it.state == "COMPILED" && it.beforeBody.isEmpty() && it.afterBody.isEmpty() })
        val drafts = dao.mappings("c").flatMap { dao.recentResourceIntents("c", it.resourceType, it.wireId) }.distinctBy { it.intentId }.map(::decodeDraft)
        val combined = drafts.joinToString("\n") { wireString(it.body) }
        assertTrue(combined.contains("target-v2"))
        assertTrue(combined.contains("untouched-v2"))
    }

    @Test
    fun compilePrunesCompiledPrivateAndWithdrawnButRetainsBlockedAndFileProtection(): Unit = runBlocking {
        // 1. Compiled note with attachment: bodies pruned, attachment path & mapping still protected.
        val sharedId = notes.insertNote(Note(title = "shared", attachments = listOf(Attachment(path = "content://protected-compiled"))))
        assertTrue(bridge.retainedAttachmentPaths().contains("content://protected-compiled"))
        compiler().compile(100)
        val compiled = dao.captures("c").single()
        assertEquals("COMPILED", compiled.state)
        assertEquals("", compiled.beforeBody)
        assertEquals("", compiled.afterBody)
        assertEquals("[]", compiled.removedReminders)
        assertTrue(bridge.retainedAttachmentPaths().contains("content://protected-compiled"))

        // 2. Private note edit: pruned on PRIVATE, no mapping allocated.
        val privateId = notes.insertNote(Note(title = "private", isLocalOnly = true))
        compiler().compile(100)
        val privateCapture = requireNotNull(dao.latestCapture("c"))
        assertEquals("PRIVATE", privateCapture.state)
        assertEquals("", privateCapture.beforeBody)
        assertEquals("", privateCapture.afterBody)
        assertTrue(dao.noteMappings(privateId).isEmpty())

        // 3. Withdrawn uncompiled capture: pruned on WITHDRAWN.
        val withdrawnId = notes.insertNote(Note(title = "will-withdraw"))
        val withdrawnPending = requireNotNull(dao.latestCapture("c"))
        notes.setNodusNoteLocality(notes.observeNodusNoteTarget(note(withdrawnId)), true)
        compiler().compile(100)
        val withdrawn = dao.captures("c").single { it.id == withdrawnPending.id }
        assertEquals("WITHDRAWN", withdrawn.state)
        assertEquals("", withdrawn.beforeBody)
        assertEquals("", withdrawn.afterBody)

        // 4. Blocked capture: bodies preserved and attachment still protected.
        val blockedId = notes.insertNote(Note(
            title = "wire-invalid",
            taskList = (0..1000).map { NoteTask(it.toLong(), "t", false) },
            attachments = listOf(Attachment(path = "content://protected-blocked"))
        ))
        compiler().compile(100)
        val blocked = requireNotNull(dao.latestCapture("c"))
        assertEquals("BLOCKED", blocked.state)
        assertTrue(blocked.afterBody.isNotEmpty())
        assertTrue(bridge.retainedAttachmentPaths().contains("content://protected-blocked"))

        // After deactivation, mapped shared note and blocked note remain ineligible for automatic cleanup.
        bridge.deactivate()
        assertFalse(bridge.cleanupEligible(sharedId))
        assertFalse(bridge.cleanupEligible(blockedId))
    }

    @Test
    fun legacyPendingBlockedAndCompiledCaptureRowsRemainCompatible(): Unit = runBlocking {
        // Legacy COMPILED row with old full-DB payload still on disk must be ignored by cleanup/retention/projection.
        val legacyCompiledNote = db.noteDao.insertNodusPreservingText(Note(title = "legacy-compiled").toEntity())
        val legacyCompiledRow = note(legacyCompiledNote)
        val legacyCompiledId = dao.addCapture(NodusLocalCapture(
            connectionId = "c", deviceId = "device", credentialEpoch = "epoch", generation = 1,
            beforeBody = legacyV1(LocalGraph(emptyList(), emptyList(), emptyList())),
            afterBody = legacyV1(LocalGraph(listOf(legacyCompiledRow), emptyList(), emptyList())),
            removedReminders = "[]", state = "COMPILED"
        ))

        // Legacy PENDING v1 row transitions to BLOCKED, retains raw payload, protects files & blocks projection.
        val legacyPath = "content://legacy-v1-retained"
        val legacyV1Id = db.noteDao.insertNodusPreservingText(Note(title = "legacy-v1", attachments = listOf(Attachment(path = legacyPath))).toEntity())
        val legacyV1Row = note(legacyV1Id)
        val legacyMap = NodusMapping("c", "legacy-m", NodusResourceType.NOTE, "", "legacy-w", "legacy-k", legacyV1Id)
        dao.addMappings("c", listOf(legacyMap))
        val legacyPendingId = dao.addCapture(NodusLocalCapture(
            connectionId = "c", deviceId = "device", credentialEpoch = "epoch", generation = 2,
            beforeBody = legacyV1(LocalGraph(listOf(legacyV1Row.copy(title = "old")), emptyList(), emptyList())),
            afterBody = legacyV1(LocalGraph(listOf(legacyV1Row), emptyList(), emptyList())),
            removedReminders = "[]"
        ))

        // Legacy PENDING full-DB v2 row compiles cleanly and is pruned.
        val v2NoteId = notes.insertNote(Note(title = "v2-normal"))
        val v2Capture = requireNotNull(dao.latestCapture("c"))
        assertNotEquals(legacyPendingId, v2Capture.id)

        compiler().compile(100)

        val blocked = dao.captures("c").single { it.id == legacyPendingId }
        assertEquals("BLOCKED", blocked.state)
        assertTrue(blocked.beforeBody.isNotEmpty() && blocked.afterBody.isNotEmpty())
        assertEquals("uncompiled_local_capture", NodusProjection(db, "c").dirtyReason(NodusResourceType.NOTE, legacyMap.wireId, "2"))
        assertTrue(bridge.retainedAttachmentPaths().contains(legacyPath))

        val compiledV2 = dao.captures("c").single { it.id == v2Capture.id }
        assertEquals("COMPILED", compiledV2.state)
        assertEquals("", compiledV2.beforeBody)
        assertEquals("", compiledV2.afterBody)

        // Legacy COMPILED row untouched and does not break deactivation/cleanup checks.
        assertEquals("COMPILED", dao.captures("c").single { it.id == legacyCompiledId }.state)
        bridge.deactivate()
        assertFalse(bridge.cleanupEligible(legacyV1Id))
        assertFalse(bridge.cleanupEligible(v2NoteId))
    }

    @Test
    fun controllerStatusAggregatesMatchOperationsCapturesConflictsAndErrors(): Unit = runBlocking {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val credentials = NodusConfigurationStore(AtomicFile(File(directory, "cfg"))) { key }
        val prefs = PreferenceRepository(MemoryPreferences(), mockk(relaxed = true))
        prefs.set(CloudService.NODUS)
        val configured = credentials.configure(NodusOrigin.parse("https://notes.example"), "synthetic-token")
        val controllerBridge = NodusAppBridge(db, selected = { true }) { credentials.configuration() }
        val service = NodusSyncService(db, controllerBridge, { credentials.configuration() }, bytes, transport, binary, { ByteArrayInputStream(byteArrayOf(1)) })
        val controller = NodusController(db, controllerBridge, credentials, bytes, service, transport, mockk(relaxed = true), prefs)

        val connId = "status-conn"
        dao.createConnection(NodusConnection(connId, configured.origin.toString(), "owner-s", configured.deviceId, configured.credentialEpoch, realmId = "realm-s"))
        controllerBridge.activate(connId)
        dao.storePage(connId, NodusStream.CHANGES, "0", null, "0", "0", false, emptyList(), emptyList())

        // Add 1 PENDING capture, 1 BLOCKED capture, 1 COMPILED capture.
        dao.addCapture(NodusLocalCapture(connectionId = connId, deviceId = configured.deviceId, credentialEpoch = configured.credentialEpoch, generation = 1, beforeBody = "", afterBody = "", removedReminders = "[]", state = "COMPILED"))
        dao.addCapture(NodusLocalCapture(connectionId = connId, deviceId = configured.deviceId, credentialEpoch = configured.credentialEpoch, generation = 2, beforeBody = "{}", afterBody = "{}", removedReminders = "[]", state = "PENDING"))
        dao.addCapture(NodusLocalCapture(connectionId = connId, deviceId = configured.deviceId, credentialEpoch = configured.credentialEpoch, generation = 3, beforeBody = "{}", afterBody = "{}", removedReminders = "[]", state = "BLOCKED", errorCode = "blocked_cap_err"))

        // Add 1 error blob + 1 pending attachment + 1 error attachment.
        dao.storeReadiness(NodusBlobTransfer(connId, "b-err", null, null, null, NodusReadiness.ERROR, "blob_err"), emptyList())
        dao.storeReadiness(
            NodusBlobTransfer(connId, "b-ok", "1", "a".repeat(64), null, NodusReadiness.LOCAL, null),
            listOf(
                org.qosp.notes.data.sync.nodus.storage.NodusAttachmentTransfer(connId, "n1", "a1", "b-ok", null, NodusReadiness.LOCAL, null),
                org.qosp.notes.data.sync.nodus.storage.NodusAttachmentTransfer(connId, "n1", "a2", "b-ok", null, NodusReadiness.ERROR, "att_err")
            )
        )

        // Add 1 pending conflict.
        val input = V2EditNote(configured.deviceId, "req-1", "1", title = WireField.Present("p"))
        val proposal = V2Proposal.Native("v2", "PATCH", "/api/v2/notes/n1", input, NodusJson.encode(V2EditNote.serializer(), input))
        val snapshot = NodusJson.decode(V2Note.serializer(), NodusFixtures.note).copy(id = "n1", revision = "2", items = emptyList(), attachments = emptyList(), reminders = emptyList(), primaryReminderId = null, tagIds = emptyList(), notebookId = null)
        val conflict = V2Conflict("conf-1", ConflictState.PENDING, "", "revision_mismatch", proposal, snapshot)
        dao.storePage(connId, NodusStream.CONFLICTS, "0", null, "1", "1", false, emptyList(), listOf(NodusConflictRecord(connId, "conf-1", "pending", "", NodusJson.encode(V2Conflict.serializer(), conflict).toByteArray())))

        val status = controller.status()
        assertTrue(status.active)
        assertEquals(2, status.pending) // 1 PENDING capture + 1 LOCAL attachment
        assertEquals(1, status.conflicted) // 1 pending conflict
        assertEquals(3, status.blocked) // 1 BLOCKED capture + 1 ERROR attachment + 1 ERROR blob
        assertEquals(0, status.unknown)
        assertTrue(status.issues.containsAll(listOf("blocked_cap_err", "att_err", "blob_err")))
        assertFalse(status.synchronized)
    }

    @Test
    fun scopedSingleNoteAndOrgMutationsAvoidFullTableGraphScans(): Unit = runBlocking {
        val bookA = books.insert(Notebook("book-a"))
        val bookB = books.insert(Notebook("book-b"))
        val tagA = tags.insert(Tag("tag-a"))
        val tagB = tags.insert(Tag("tag-b"))
        repeat(5) { i ->
            val id = notes.insertNote(Note(title = "other-$i", content = "payload-$i", notebookId = bookB))
            tags.addTagToNote(tagB, id, shouldSync = false)
        }
        val target = notes.insertNote(Note(title = "target", content = "initial", notebookId = bookA))
        tags.addTagToNote(tagA, target, shouldSync = false)
        compiler().compile(100)

        fun assertNoFullGraphScans(label: String, sqls: List<String>) {
            val normalized = sqls.map { it.replace(Regex("\\s+"), " ").trim().uppercase() }
            assertTrue("$label must not issue VACUUM: $normalized", normalized.none { it.startsWith("VACUUM") })
            assertTrue("$label must not full-scan notes: $normalized", normalized.none { it.contains("FROM NOTES") && !it.contains("WHERE") })
            assertTrue("$label must not full-scan tags: $normalized", normalized.none { it.contains("FROM TAGS") && !it.contains("WHERE") })
            assertTrue("$label must not full-scan notebooks: $normalized", normalized.none { it.contains("FROM NOTEBOOKS") && !it.contains("WHERE") })
            assertTrue("$label must not scan all active note root mappings: $normalized", normalized.none {
                it.contains("FROM NODUS_MAPPINGS") && it.contains("LOCALROWID IS NOT NULL")
            })
        }

        // 1. Single-note editor text patch (and coalescing follow-up).
        executedSql.clear()
        notes.patchEditorText(target, title = "edited-1", content = "body-1")
        notes.patchEditorText(target, title = "edited-2", content = "body-2")
        assertNoFullGraphScans("patchEditorText", executedSql.toList())
        assertTrue("Expected targeted notes lookup", executedSql.any { it.uppercase().contains("FROM NOTES WHERE ID") })

        // 2. Single-note flag edit.
        executedSql.clear()
        notes.patchActivityPin(target, true)
        assertNoFullGraphScans("patchActivityPin", executedSql.toList())

        // 3. Single-note insert.
        executedSql.clear()
        val created = notes.insertNote(Note(title = "fresh", content = "new", notebookId = bookA))
        assertNoFullGraphScans("insertNote", executedSql.toList())
        assertEquals("fresh", note(created).title)

        // 4. Tag membership add/remove and scoped tag delete.
        executedSql.clear()
        tags.addTagToNote(tagA, created, shouldSync = false)
        tags.deleteTagFromNote(tagA, created, shouldSync = false)
        assertNoFullGraphScans("tagMembership", executedSql.toList())

        executedSql.clear()
        tags.delete(Tag("tag-a", tagA), shouldSync = false)
        assertNoFullGraphScans("tagDelete", executedSql.toList())

        compiler().compile(100)
        assertTrue(dao.captures("c").all { it.state == "COMPILED" && it.beforeBody.isEmpty() && it.afterBody.isEmpty() })
    }

    @Test
    fun preExistingTerminalCapturePayloadsAreReclaimedWithoutTouchingActiveOrBlockedRows(): Unit = runBlocking {
        val noteId = notes.insertNote(Note(title = "retained", attachments = listOf(Attachment(path = "content://still-needed"))))
        val row = note(noteId)
        compiler().compile(100)

        val largeBody = localJson.encodeToString(LocalGraph(listOf(row.copy(content = "x".repeat(4096))), emptyList(), emptyList(), version = 2, lifetimes = listOf(LocalNoteLifetime(noteId))))
        val malformedBody = "{\"version\":99,\"notes\":[{\"broken\":true}]}"
        val legacyV1Body = legacyV1(LocalGraph(listOf(row), emptyList(), emptyList()))

        val compiledOld = dao.addCapture(NodusLocalCapture(connectionId = "c", deviceId = "device", credentialEpoch = "epoch", generation = 10, beforeBody = largeBody, afterBody = largeBody, removedReminders = "[1,2]", state = "COMPILED"))
        val privateOld = dao.addCapture(NodusLocalCapture(connectionId = "c", deviceId = "device", credentialEpoch = "epoch", generation = 11, beforeBody = largeBody, afterBody = largeBody, removedReminders = "[]", state = "PRIVATE"))
        val withdrawnOld = dao.addCapture(NodusLocalCapture(connectionId = "c", deviceId = "device", credentialEpoch = "epoch", generation = 12, beforeBody = largeBody, afterBody = largeBody, removedReminders = "[]", state = "WITHDRAWN", errorCode = "captured_lifetime_withdrawn"))
        val blockedMalformed = dao.addCapture(NodusLocalCapture(connectionId = "c", deviceId = "device", credentialEpoch = "epoch", generation = 13, beforeBody = legacyV1Body, afterBody = malformedBody, removedReminders = "[9]", state = "BLOCKED", errorCode = "local_graph_not_compilable"))
        val pendingLegacy = dao.addCapture(NodusLocalCapture(connectionId = "other-conn", deviceId = "device", credentialEpoch = "epoch", generation = 14, beforeBody = legacyV1Body, afterBody = legacyV1Body, removedReminders = "[7]", state = "PENDING"))
        val compilingLegacy = dao.addCapture(NodusLocalCapture(connectionId = "other-conn", deviceId = "device", credentialEpoch = "epoch", generation = 15, beforeBody = legacyV1Body, afterBody = legacyV1Body, removedReminders = "[8]", state = "COMPILING"))
        val unknownState = dao.addCapture(NodusLocalCapture(connectionId = "other-conn", deviceId = "device", credentialEpoch = "epoch", generation = 16, beforeBody = malformedBody, afterBody = malformedBody, removedReminders = "[]", state = "UNKNOWN_STATE"))

        executedSql.clear()
        compiler().compile(20)
        assertTrue("Reclamation must not run VACUUM", executedSql.none { it.trim().uppercase().startsWith("VACUUM") })

        val byId = dao.allCaptures().associateBy { it.id }

        // Terminal rows keep row markers & state/errorCode, with payloads reclaimed.
        assertEquals("COMPILED", byId.getValue(compiledOld).state)
        assertEquals("", byId.getValue(compiledOld).beforeBody)
        assertEquals("", byId.getValue(compiledOld).afterBody)
        assertEquals("[]", byId.getValue(compiledOld).removedReminders)

        assertEquals("PRIVATE", byId.getValue(privateOld).state)
        assertEquals("", byId.getValue(privateOld).beforeBody)
        assertEquals("", byId.getValue(privateOld).afterBody)

        assertEquals("WITHDRAWN", byId.getValue(withdrawnOld).state)
        assertEquals("captured_lifetime_withdrawn", byId.getValue(withdrawnOld).errorCode)
        assertEquals("", byId.getValue(withdrawnOld).beforeBody)
        assertEquals("", byId.getValue(withdrawnOld).afterBody)

        // Active, blocked, malformed, and unknown-state rows are completely untouched.
        assertEquals(legacyV1Body, byId.getValue(blockedMalformed).beforeBody)
        assertEquals(malformedBody, byId.getValue(blockedMalformed).afterBody)
        assertEquals("[9]", byId.getValue(blockedMalformed).removedReminders)

        assertEquals(legacyV1Body, byId.getValue(pendingLegacy).beforeBody)
        assertEquals(legacyV1Body, byId.getValue(pendingLegacy).afterBody)
        assertEquals("[7]", byId.getValue(pendingLegacy).removedReminders)

        assertEquals(legacyV1Body, byId.getValue(compilingLegacy).beforeBody)
        assertEquals(legacyV1Body, byId.getValue(compilingLegacy).afterBody)
        assertEquals("[8]", byId.getValue(compilingLegacy).removedReminders)

        assertEquals(malformedBody, byId.getValue(unknownState).beforeBody)
        assertEquals(malformedBody, byId.getValue(unknownState).afterBody)

        // Idempotent: second reclamation updates 0 rows.
        assertEquals(0, dao.pruneTerminalCapturePayloads(100))

        // Retention still fails closed on malformed BLOCKED row, and attachment transfer remains protected.
        assertTrue(runCatching { bridge.retainedAttachmentPaths() }.isFailure)
        assertTrue(dao.allAttachmentTransfers().any { it.sourceUri == "content://still-needed" })
    }

    @Test
    fun notebookInsertWithExplicitPositiveIdCapturesReplacementAndAffectedNotes(): Unit = runBlocking {
        val nbId = books.insert(Notebook("original"))
        val linkedNoteId = notes.insertNote(Note(title = "linked", notebookId = nbId))
        val otherNoteId = notes.insertNote(Note(title = "other"))
        compiler().compile(100)

        executedSql.clear()
        books.insert(Notebook("replaced", nbId))

        val capture = requireNotNull(dao.latestCapture("c"))
        val beforeGraph = localJson.decodeFromString<LocalGraph>(capture.beforeBody)
        val afterGraph = localJson.decodeFromString<LocalGraph>(capture.afterBody)

        assertEquals(listOf(nbId), beforeGraph.notebooks.map { it.id })
        assertEquals("original", beforeGraph.notebooks.single().name)
        assertEquals(listOf(nbId), afterGraph.notebooks.map { it.id })
        assertEquals("replaced", afterGraph.notebooks.single().name)
        assertEquals(listOf(linkedNoteId), beforeGraph.notes.map { it.id })
        assertEquals(nbId, beforeGraph.notes.single().notebookId)
        assertEquals(listOf(linkedNoteId), afterGraph.notes.map { it.id })
        assertEquals(null, afterGraph.notes.single().notebookId)
        assertFalse(capture.afterBody.contains("other"))
        assertFalse(beforeGraph.notes.any { it.id == otherNoteId })

        compiler().compile(100)
        val drafts = dao.mappings("c").flatMap { dao.recentResourceIntents("c", it.resourceType, it.wireId) }.distinctBy { it.intentId }.map(::decodeDraft)
        val bodies = drafts.joinToString("\n") { wireString(it.body) }
        assertTrue("Expected notebook rename draft: $bodies", bodies.contains("\"name\":\"replaced\""))
        assertTrue("Expected note notebookId cleared draft: $bodies", bodies.contains("\"notebookId\":null"))
    }

    @Test
    fun syncServiceDrainsLargeLegacyTerminalBacklogAcrossMultipleBoundedBatches(): Unit = runBlocking {
        repeat(125) { idx ->
            dao.addCapture(NodusLocalCapture(
                connectionId = "c", deviceId = "device", credentialEpoch = "epoch", generation = (idx + 1).toLong(),
                beforeBody = "{\"legacy\":$idx}", afterBody = "{\"legacy\":$idx}", removedReminders = "[]", state = "COMPILED"
            ))
        }
        val service = NodusSyncService(db, bridge, { config }, bytes, transport, binary, { ByteArrayInputStream(byteArrayOf(1)) })
        transport.pages.add(org.qosp.notes.data.sync.nodus.V2Changes(emptyList(), "0", "0", false))
        val first = service.run()
        assertTrue("First pass should report pending while >100 terminal rows remain", first.pending)
        assertEquals(androidx.work.ListenableWorker.Result.retry(), first.workerResult())
        assertTrue(dao.hasUnprunedTerminalCaptures())
        assertEquals(25, dao.captures("c").count { it.beforeBody.isNotEmpty() })

        transport.pages.add(org.qosp.notes.data.sync.nodus.V2Changes(emptyList(), "0", "0", false))
        val second = service.run()
        assertFalse("Second pass should finish remaining 25 rows", second.pending)
        assertEquals(androidx.work.ListenableWorker.Result.success(), second.workerResult())
        assertFalse(dao.hasUnprunedTerminalCaptures())
        assertEquals(125, dao.captures("c").size)
        assertTrue(dao.captures("c").all { it.state == "COMPILED" && it.beforeBody.isEmpty() && it.afterBody.isEmpty() })
    }

    @Test
    fun coalescingLookupOnlyReadsLatestRowWhenItIsPending(): Unit = runBlocking {
        val id = notes.insertNote(Note(title = "v0"))
        // Keep the first capture PENDING, then insert a newer legacy COMPILED row after it.
        val olderPending = requireNotNull(dao.latestCapture("c"))
        dao.addCapture(NodusLocalCapture(
            connectionId = "c", deviceId = "device", credentialEpoch = "epoch", generation = 99,
            beforeBody = "{\"legacy\":\"huge\"}", afterBody = "{\"legacy\":\"huge\"}", removedReminders = "[]", state = "COMPILED"
        ))

        assertEquals(null, dao.latestPendingCapture("c"))

        executedSql.clear()
        notes.patchEditorText(id, title = "v1")
        val captureQueries = executedSql.filter { it.uppercase().contains("FROM NODUS_CAPTURES") }
        assertTrue("Expected latestPendingCapture query filtering state='PENDING': $captureQueries",
            captureQueries.any { it.uppercase().contains("STATE='PENDING'") })

        // Must NOT coalesce onto the older PENDING row behind the newer COMPILED row.
        val newest = requireNotNull(dao.latestCapture("c"))
        assertNotEquals(olderPending.id, newest.id)
        assertEquals("PENDING", newest.state)
        assertEquals("v1", localJson.decodeFromString<LocalGraph>(newest.afterBody).notes.single().title)
    }
}
