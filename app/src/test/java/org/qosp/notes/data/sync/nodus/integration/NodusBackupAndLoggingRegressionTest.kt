package org.qosp.notes.data.sync.nodus.integration

import android.util.Log
import androidx.room.Room
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.repo.NoteRepositoryImpl
import org.qosp.notes.data.sync.core.BackendProvider
import org.qosp.notes.data.sync.core.ProcessRemoteActions
import org.qosp.notes.data.sync.nodus.NodusConfiguration
import org.qosp.notes.data.sync.nodus.NodusFixtures
import org.qosp.notes.data.sync.nodus.NodusJson
import org.qosp.notes.data.sync.nodus.NodusOrigin
import org.qosp.notes.data.sync.nodus.V2Changes
import org.qosp.notes.data.sync.nodus.engine.NodusAttachments
import org.qosp.notes.data.sync.nodus.engine.NodusBinaryTransport
import org.qosp.notes.data.sync.nodus.engine.NodusByteStore
import org.qosp.notes.data.sync.nodus.engine.NodusDownload
import org.qosp.notes.data.sync.nodus.engine.NodusEngineTransport
import org.qosp.notes.data.sync.nodus.engine.NodusHttpResult
import org.qosp.notes.data.sync.nodus.storage.NodusConnection
import org.qosp.notes.data.sync.nodus.storage.NodusLocalCapture
import org.qosp.notes.data.sync.nodus.storage.NodusOutbox
import org.qosp.notes.di.SyncScope
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class NodusBackupAndLoggingRegressionTest {
    private lateinit var db: AppDatabase
    private lateinit var directory: File
    private lateinit var bridge: NodusAppBridge
    private lateinit var bytes: NodusByteStore
    private lateinit var config: NodusConfiguration
    private lateinit var scope: CoroutineScope
    private lateinit var notes: NoteRepositoryImpl

    private val emptyChangesTransport = object : NodusEngineTransport {
        override suspend fun get(configuration: NodusConfiguration, path: String, query: Map<String, String>): NodusHttpResult {
            val body = when (path) {
                "/api/v2/capabilities" -> NodusFixtures.capabilities
                "/api/v2/changes" -> NodusJson.encode(V2Changes.serializer(), V2Changes(emptyList(), "0", "0", false))
                else -> error("unexpected read: $path")
            }
            return NodusHttpResult(200, body.toByteArray())
        }

        override suspend fun send(configuration: NodusConfiguration, operation: NodusOutbox): NodusHttpResult =
            error("unexpected send")
    }

    private val unusedBinaryTransport = object : NodusBinaryTransport {
        override suspend fun upload(configuration: NodusConfiguration, operation: NodusOutbox, source: File): NodusHttpResult =
            error("unexpected upload")

        override suspend fun download(configuration: NodusConfiguration, blobId: String): NodusDownload =
            error("unexpected download")
    }

    @Before
    fun setup(): Unit = runBlocking {
        ShadowLog.clear()
        directory = Files.createTempDirectory("nodus-issue4").toFile()
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        config = NodusConfiguration(NodusOrigin.parse("https://notes.example"), "synthetic-token", "epoch-1", "device-1")
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        bridge = NodusAppBridge(db) { config }
        bytes = NodusByteStore(
            File(directory, "bytes"),
            publish = { from, to -> Files.createLink(to.toPath(), from.toPath()); Unit },
            syncDirectory = {}
        )
        val backend = mockk<BackendProvider>(relaxed = true).also { every { it.isSyncing } returns false }
        val actions = mockk<ProcessRemoteActions>(relaxed = true)
        notes = NoteRepositoryImpl(
            db.noteDao,
            db.idMappingDao,
            db.reminderDao,
            backend,
            mockk(relaxed = true),
            actions,
            SyncScope(scope),
            mockk(relaxed = true),
            bridge
        )
        db.nodusDao.createConnection(
            NodusConnection("conn-1", config.origin.toString(), "owner-1", config.deviceId, config.credentialEpoch, realmId = "realm-fixture")
        )
        bridge.activate("conn-1")
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
        directory.deleteRecursively()
        ShadowLog.clear()
    }

    private fun mainSourceDir(): File {
        val candidates = listOf(File("src/main"), File("app/src/main"))
        return candidates.first { File(it, "AndroidManifest.xml").isFile }
    }

    private fun parseXml(file: File): Element =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file).documentElement

    @Test
    fun manifestDisablesAutoBackupAndConfiguresCloudAndDeviceTransferExclusionsWhilePreservingBackupService() {
        val mainDir = mainSourceDir()
        val manifest = parseXml(File(mainDir, "AndroidManifest.xml"))
        val androidNs = "http://schemas.android.com/apk/res/android"
        val app = manifest.getElementsByTagName("application").item(0) as Element

        assertEquals("false", app.getAttributeNS(androidNs, "allowBackup"))
        assertEquals("@xml/data_extraction_rules", app.getAttributeNS(androidNs, "dataExtractionRules"))
        assertEquals("@xml/backup_rules", app.getAttributeNS(androidNs, "fullBackupContent"))

        val services = (0 until app.getElementsByTagName("service").length).map {
            (app.getElementsByTagName("service").item(it) as Element).getAttributeNS(androidNs, "name")
        }
        assertTrue(services.contains("org.qosp.notes.components.backup.BackupService"))

        val extractionRules = parseXml(File(mainDir, "res/xml/data_extraction_rules.xml"))
        for (sectionName in listOf("cloud-backup", "device-transfer")) {
            val section = extractionRules.getElementsByTagName(sectionName).item(0) as? Element
            assertNotNull("Missing <$sectionName> section in data_extraction_rules.xml", section)
            val excludes = (0 until section!!.getElementsByTagName("exclude").length).map { i ->
                val el = section.getElementsByTagName("exclude").item(i) as Element
                el.getAttribute("domain") to el.getAttribute("path")
            }.toSet()
            assertTrue("$sectionName must exclude database", ("database" to ".") in excludes)
            assertTrue(
                "$sectionName must exclude nodus-bytes or all files",
                ("file" to ".") in excludes || ("file" to "nodus-bytes") in excludes
            )
        }

        val backupRules = parseXml(File(mainDir, "res/xml/backup_rules.xml"))
        val fullExcludes = (0 until backupRules.getElementsByTagName("exclude").length).map { i ->
            val el = backupRules.getElementsByTagName("exclude").item(i) as Element
            el.getAttribute("domain") to el.getAttribute("path")
        }.toSet()
        assertTrue(("database" to ".") in fullExcludes)
        assertTrue(("file" to ".") in fullExcludes || ("file" to "nodus-bytes") in fullExcludes)
    }

    @Test
    fun syncServiceLogsSafeDiagnosticsOnReminderReconciliationFailure() = runBlocking {
        ShadowLog.clear()
        val service = NodusSyncService(
            db = db,
            bridge = bridge,
            configuration = { config },
            bytes = bytes,
            json = emptyChangesTransport,
            binary = unusedBinaryTransport,
            openSource = { ByteArrayInputStream(ByteArray(0)) },
            reconcileReminders = NodusReminderReconciliation {
                throw IllegalStateException("Bearer leak-token-123 https://secret.example/notes")
            }
        )

        val result = service.run()
        assertTrue(result.pending)
        assertTrue("alarm_reconciliation_failed" in result.blocked)

        val logs = ShadowLog.getLogsForTag("NodusSyncService")
        assertTrue(logs.any {
            it.type == Log.WARN &&
                it.msg.contains("alarm_reconciliation_failed") &&
                it.msg.contains("IllegalStateException") &&
                it.throwable == null
        })
        assertFalse(ShadowLog.getLogs().any {
            it.msg.contains("leak-token-123") || it.msg.contains("secret.example")
        })
    }

    @Test
    fun syncServiceLogsSafeDiagnosticsOnExecutionInterrupted() = runBlocking {
        ShadowLog.clear()
        var reconcileCalls = 0
        val service = NodusSyncService(
            db = db,
            bridge = bridge,
            configuration = { config },
            bytes = bytes,
            json = emptyChangesTransport,
            binary = unusedBinaryTransport,
            openSource = { ByteArrayInputStream(ByteArray(0)) },
            reconcileReminders = NodusReminderReconciliation {
                reconcileCalls++
                if (reconcileCalls > 1) {
                    throw IllegalStateException("Bearer super-secret-token https://private.example/api/v2/changes")
                }
            }
        )

        val result = service.run()
        assertTrue(result.pending)
        assertTrue("execution_interrupted" in result.blocked)

        val logs = ShadowLog.getLogsForTag("NodusSyncService")
        assertTrue(logs.any {
            it.type == Log.WARN &&
                it.msg.contains("conn-1") &&
                it.msg.contains("execution_interrupted") &&
                it.msg.contains("IllegalStateException") &&
                it.throwable == null
        })
        assertFalse(ShadowLog.getLogs().any {
            it.msg.contains("super-secret-token") || it.msg.contains("private.example")
        })
    }

    @Test
    fun captureCompilerLogsSafeDiagnosticsOnCompileFailure() = runBlocking {
        ShadowLog.clear()
        val captureId = db.nodusDao.addCapture(
            NodusLocalCapture(
                connectionId = "conn-1",
                deviceId = config.deviceId,
                credentialEpoch = config.credentialEpoch,
                generation = 1L,
                beforeBody = "{malformed-secret-note-content}",
                afterBody = "{malformed}",
                removedReminders = "[]"
            )
        )
        val transfers = NodusAttachments(db, "conn-1", { config }, bytes, emptyChangesTransport, unusedBinaryTransport)

        NodusCaptureCompiler(db, bridge, transfers).compile()

        val updated = db.nodusDao.captures("conn-1").single { it.id == captureId }
        assertEquals("BLOCKED", updated.state)
        assertEquals("local_graph_not_compilable", updated.errorCode)

        val logs = ShadowLog.getLogsForTag("NodusCaptureCompiler")
        val warn = logs.firstOrNull { it.type == Log.WARN }
        assertNotNull(warn)
        assertTrue(warn!!.msg.contains("captureId=$captureId"))
        assertTrue(warn.msg.contains("local_graph_not_compilable"))
        assertTrue(warn.msg.contains("exception="))
        assertNull(warn.throwable)
        assertFalse(ShadowLog.getLogs().any { it.msg.contains("malformed-secret-note-content") })
    }

    @Test
    fun noteRepositoryDoesNotLogNoteTitleOnInsertOrUpdate() = runBlocking {
        ShadowLog.clear()
        val secretInsertTitle = "PRIVATE_NOTE_TITLE_INSERT_98765"
        val secretUpdateTitle = "PRIVATE_NOTE_TITLE_UPDATE_54321"

        val id = notes.insertNote(Note(title = secretInsertTitle, content = "body"), sync = false)
        val stored = db.noteDao.getById(id).first()!!
        notes.updateNotes(stored.copy(title = secretUpdateTitle), sync = false)

        val repoLogs = ShadowLog.getLogsForTag("NoteRepositoryImpl")
        assertTrue(repoLogs.any { it.msg.contains("insertNote:") })
        assertTrue(repoLogs.any { it.msg.contains("updateNote:") })
        assertFalse(ShadowLog.getLogs().any {
            it.msg.contains(secretInsertTitle) || it.msg.contains(secretUpdateTitle)
        })
    }
}
