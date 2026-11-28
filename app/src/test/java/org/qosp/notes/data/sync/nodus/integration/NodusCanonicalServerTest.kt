package org.qosp.notes.data.sync.nodus.integration

import android.util.AtomicFile
import androidx.room.Room
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.data.sync.nodus.storage.NodusResourceType
import org.qosp.notes.data.sync.nodus.storage.NodusOutbox
import org.qosp.notes.preferences.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import javax.crypto.KeyGenerator

/** Explicit opt-in: real Go server/CLI + Android application classes on a HOST JVM.
 * This is not native emulator/device, browser OIDC, installed-build or production acceptance.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NodusCanonicalServerTest {
    @Test(timeout=480000) fun pairedClientRetainsAssetsMetadataOrderAndUncertainRequestsForCliVerification():Unit=runBlocking {
        val path=System.getProperty("nodus.fixture.dir")
        assumeTrue("Opt-in canonical TLS fixture was not supplied",!path.isNullOrBlank())
        var phase="fixture"
        val started=System.nanoTime()
        var db:AppDatabase?=null
        val directory=Files.createTempDirectory("nodus-canonical-android").toFile()
        println("canonical_client_artifacts=${directory.absolutePath}") // Non-secret location; contents remain private and retained.
        try {
            val fixture=CanonicalFixture(Path.of(path!!))
            phase="cli_seed"
            val seed=fixture.call("seed",mapOf("scenario" to "inline-assets"))
            val noteId=seed.getValue("noteId").jsonPrimitive.content
            val expectedSource=seed.getValue("source").jsonPrimitive.content
            val entries=seed.getValue("assets").jsonArray.map {it.jsonObject}
            val tls=HandshakeCertificates.Builder().addTrustedCertificate(fixture.ca).build()
            fun trusted(client:OkHttpClient)=client.newBuilder().sslSocketFactory(tls.sslSocketFactory(),tls.trustManager).build()
            val audit=CanonicalSendAudit(fixture.origin.toString())
            val actualJson=NodusHttpEngineTransport {trusted(NodusTransport(it).client)}
            val json=object:NodusEngineTransport {
                override suspend fun get(configuration:NodusConfiguration,path:String,query:Map<String,String>)=actualJson.get(configuration,path,query)
                override suspend fun send(configuration:NodusConfiguration,operation:NodusOutbox):NodusHttpResult {
                    audit.verify(configuration,operation);return actualJson.send(configuration,operation)
                }
            }
            val actualBinary=NodusHttpBinaryTransport {trusted(NodusTransport(it).binaryClient)}
            val binary=object:NodusBinaryTransport {
                override suspend fun upload(configuration:NodusConfiguration,operation:NodusOutbox,source:File):NodusHttpResult {
                    audit.verify(configuration,operation);return actualBinary.upload(configuration,operation,source)
                }
                override suspend fun download(configuration:NodusConfiguration,blobId:String)=actualBinary.download(configuration,blobId)
            }
            var publicTokenId:String?=null
            val actualPairing=NodusHttpPairingTransport(trusted(OkHttpClient.Builder()
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE).build()))
            val pairing=object:NodusPairingTransport {
                override suspend fun redeem(origin:NodusOrigin,input:PairingRedeemInput):NodusHttpResult {
                    val result=actualPairing.redeem(origin,input)
                    if(result.status==200)publicTokenId=NodusJson.decode(PairingRedeem.serializer(),wireString(result.body)).tokenId
                    return result
                }
            }
            val databaseFile=File(directory,"android.db").path
            fun openDb()=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,databaseFile).allowMainThreadQueries().build()
            val database=openDb().also {db=it}
            val bytes=NodusByteStore(File(directory,"bytes"),publish={from,to->Files.createLink(to.toPath(),from.toPath());Unit},syncDirectory={ dir ->
                java.nio.channels.FileChannel.open(dir.toPath(),java.nio.file.StandardOpenOption.READ).use {it.force(true)}
            })
            val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
            val credentials=NodusConfigurationStore(AtomicFile(File(directory,"test-credential"))){key}
            val preferences=PreferenceRepository(MemoryPreferences(),io.mockk.mockk(relaxed=true))
            preferences.set(CloudService.NODUS)
            val bridge=NodusAppBridge(database,selected={preferences.get<CloudService>().first()==CloudService.NODUS}) {credentials.configuration()}
            val service=NodusSyncService(database,bridge,{credentials.configuration()},bytes,json,binary,{uri->File(java.net.URI(uri)).inputStream()})
            val controller=NodusController(database,bridge,credentials,bytes,service,json,pairing,preferences)
            phase="pairing"
            val pairingCode=fixture.call("issue_pairing",mapOf("label" to "Android host-JVM acceptance")).getValue("code").jsonPrimitive.content
            controller.pair(fixture.origin.toString(),pairingCode,true)
            controller.activate(true)
            suspend fun synchronize()=withTimeout(120000) {
                while(true) {
                    val result=controller.execute()
                    if(!result.pending && controller.status().synchronized)break
                    // A first pull can legitimately wait for newly discovered attachment bytes.
                    // Retry-After remains real wall-clock time; never fake a resource acknowledgement.
                    check(result.pending || result.retryAtMillis!=null) {"canonical_sync_blocked"}
                    delay(result.retryAtMillis?.let {(it-System.currentTimeMillis()).coerceIn(50,1000)} ?: 50)
                }
            }
            phase="download_projection"
            synchronize()
            val connectionId=controller.status().connectionId!!
            val localId=database.nodusDao.mappingByWire(connectionId,NodusResourceType.NOTE,noteId)!!.localRowId!!
            val local=database.noteDao.getById(localId).first()!!
            assertEquals(expectedSource,local.content)
            val assets=NodusLocalAssets(database,bytes)
            var livePng:JsonObject?=null
            for(entry in entries) {
                val blobId=entry.getValue("blobId").jsonPrimitive.content
                val destination="/api/v2/blobs/$blobId/content"
                val deleted=entry.getValue("deleted").jsonPrimitive.boolean
                if(deleted) {
                    assertThrows(Exception::class.java){runBlocking{assets.resolve(localId,destination,true)}}
                    continue
                }
                val asset=assets.resolve(localId,destination,false)
                val payload=assets.open(asset).use {it.readBytes()}
                val hash=MessageDigest.getInstance("SHA-256").digest(payload).joinToString(""){"%02x".format(it.toInt() and 255)}
                assertEquals(entry.getValue("sha256").jsonPrimitive.content,hash)
                assertEquals(entry.getValue("size").jsonPrimitive.content,payload.size.toString())
                if(entry.getValue("mediaType").jsonPrimitive.content=="image/png") {
                    assets.resolve(localId,destination,true)
                    livePng=entry
                } else assertThrows(Exception::class.java){runBlocking{assets.resolve(localId,destination,true)}}
            }
            val png=requireNotNull(livePng)
            phase="android_capture_upload"
            val originalAsset=assets.resolve(localId,"/api/v2/blobs/${png.getValue("blobId").jsonPrimitive.content}/content",true)
            val originalBytes=assets.open(originalAsset).use {it.readBytes()}
            val inputFile=File(directory,"original-upload.png").apply {writeBytes(originalBytes)}
            bridge.mutate {
                database.noteDao.update(database.noteDao.getById(localId).first()!!.let {note->note.copy(attachments=note.attachments+Attachment(Attachment.Type.IMAGE,inputFile.toURI().toString(),"Android retained upload","android.png"))}.toEntity())
            }
            val transfers=NodusAttachments(database,connectionId,{credentials.configuration()},bytes,json,binary)
            NodusCaptureCompiler(database,bridge,transfers).compile()
            val added=database.noteDao.getById(localId).first()!!.attachments.last()
            val root=database.nodusDao.mappingByWire(connectionId,NodusResourceType.NOTE,noteId)!!
            val transfer=transfers.capture(root.mappingId,added.localKey!!,added,"application/octet-stream"){inputFile.inputStream()}
            inputFile.writeText("changed after private staging")
            synchronize()
            val verification=fixture.call("verify_blob",mapOf("blobId" to transfer.blobId))
            assertEquals(png.getValue("sha256").jsonPrimitive.content,verification.getValue("sha256").jsonPrimitive.content)
            assertEquals(originalBytes.size.toString(),verification.getValue("size").jsonPrimitive.content)
            assertEquals(expectedSource,database.noteDao.getById(localId).first()!!.content)
            val recovery=CanonicalAttachmentScenarios(fixture,database,bytes,bridge,controller,credentials,json,directory,{publicTokenId},{synchronize()},{next->
                phase=next;println("canonical_phase=$next elapsed_ms=${(System.nanoTime()-started)/1_000_000}")
            })
                .run(noteId,localId,png.getValue("blobId").jsonPrimitive.content,entries.single{it.getValue("mediaType").jsonPrimitive.content=="image/svg+xml"}.getValue("blobId").jsonPrimitive.content)
            phase="offline_reopen"
            val beforeOffline=fixture.call("observations").getValue("requests")
            database.close();db=null
            val reopened=openDb().also {db=it}
            val reopenedAssets=NodusLocalAssets(reopened,bytes)
            val retained=reopenedAssets.resolve(localId,"/api/v2/blobs/${transfer.blobId}/content",true)
            assertArrayEquals(originalBytes,reopenedAssets.open(retained).use {it.readBytes()})
            assertEquals(recovery.source,reopened.noteDao.getById(localId).first()!!.content)
            val reopenedDrafts=NodusAttachmentDrafts(File(directory,"attachment-drafts")){dir->
                java.nio.channels.FileChannel.open(dir.toPath(),java.nio.file.StandardOpenOption.READ).use{it.force(true)}
            }
            val reopenedEdits=NodusAttachmentEdits(reopened,NodusAppBridge(reopened){credentials.configuration()},reopenedDrafts)
            val recovered=reopenedEdits.resume(localId,recovery.draft.id)
            assertTrue(recovered.readOnly);assertEquals(recovery.draft.fileName,recovered.draft.fileName)
            assertEquals(recovery.draft.observedRevision,recovered.draft.observedRevision);assertEquals(recovery.draft.frozen,recovered.draft.frozen)
            val frozen=requireNotNull(recovered.draft.frozen)
            assertArrayEquals(frozen.body.toByteArray(),reopened.nodusDao.outbox(connectionId,frozen.operationId)!!.body)
            assertEquals(beforeOffline,fixture.call("observations").getValue("requests"))
        } catch (error: Throwable) {
            // Keep code locations privately without exception messages, causes, payloads or credentials.
            runCatching {
                val trace=File(directory,"failure-frames.txt").toPath()
                Files.createFile(trace,java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")))
                Files.write(trace,listOf("phase=$phase","type=${error.javaClass.name}","control=${(error as? CanonicalFixtureControlFailure)?.code.orEmpty()}")+error.stackTrace.map{it.toString()})
            }
            // Pairing material and raw HTTP/control errors must never enter JUnit/Gradle logs.
            throw AssertionError("canonical_acceptance_failed:$phase:${(error as? CanonicalFixtureControlFailure)?.code ?: error.javaClass.simpleName}")
        } finally {
            db?.close()
            // Keep this real-API acceptance client's private DB, journal, bytes and test
            // credential for separately approved inspection/cleanup, including on failure.
        }
    }
}
