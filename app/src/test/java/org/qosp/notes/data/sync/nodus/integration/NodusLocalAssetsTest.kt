package org.qosp.notes.data.sync.nodus.integration

import android.graphics.Bitmap
import androidx.room.Room
import coil.request.Options
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.ui.utils.coil.NodusAssetFetcher
import org.qosp.notes.ui.utils.coil.NodusAssetImage
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NodusLocalAssetsTest {
    private lateinit var db: AppDatabase
    private lateinit var directory: File
    private lateinit var bytes: NodusByteStore
    private lateinit var payload: ByteArray
    private lateinit var blob: NodusStoredBytes
    private val dao get()=db.nodusDao
    private val destination="/api/v2/blobs/shared/content"
    private val source="# Exact source\n\n![Unicode æøå](/api/v2/blobs/shared/content)  \n[File](/api/v2/blobs/shared/content)\n"
    private fun assets()=NodusLocalAssets(db,bytes)
    private suspend fun localId(wire:String)=dao.mappingByWire("c",NodusResourceType.NOTE,wire)!!.localRowId!!
    private fun openDatabase() {
        db=Room.databaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java,File(directory,"notes.db").path).allowMainThreadQueries().build()
    }
    @Before fun setup():Unit=runBlocking {
        directory=Files.createTempDirectory("nodus-local-assets").toFile()
        bytes=NodusByteStore(File(directory,"bytes"),publish={from,to->Files.createLink(to.toPath(),from.toPath());Unit},syncDirectory={})
        openDatabase()
        payload=ByteArrayOutputStream().use { out ->
            Bitmap.createBitmap(2,2,Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }.compress(Bitmap.CompressFormat.PNG,100,out)
            out.toByteArray()
        }
        blob=bytes.install({ByteArrayInputStream(payload)})
        dao.createConnection(NodusConnection("c","https://notes.example/","owner","device","epoch",realmId="realm"))
        dao.putIntegration(NodusIntegrationState(configuredConnectionId="c",origin="https://notes.example/")) // Offline: no credential or active connection required.
        dao.addMappings("c",listOf(NodusMapping("c","blob-map",NodusResourceType.BLOB,"","shared","blob-local",null)))
        val metadata=V2Blob("shared",blob.size,blob.sha256,"image/png",BlobState.READY,"1","2000-01-01T00:00:00Z")
        dao.storeBlobMetadata(NodusSnapshot("c",NodusResourceType.BLOB,"shared","1",NodusJson.encode(V2Blob.serializer(),metadata).toByteArray(),false))
        dao.storeReadiness(NodusBlobTransfer("c","shared",blob.size,blob.sha256,bytes.file(blob.id).toURI().toString(),NodusReadiness.AVAILABLE,null),emptyList())
        val base=NodusJson.decode(V2Note.serializer(),NodusFixtures.note).copy(kind=NoteKind.TEXT,text=source,state=NoteState.LIVE,trashedAt=null,sourceTrashedAt=null,
            items=emptyList(),reminders=emptyList(),primaryReminderId=null,tagIds=emptyList(),notebookId=null)
        val notes=listOf(base.copy(id="one",revision="2",attachments=listOf(V2Attachment("ref-one","shared",AttachmentKind.IMAGE,"alt metadata","image.png",0,false))),
            base.copy(id="two",revision="3",attachments=listOf(V2Attachment("ref-two","shared",AttachmentKind.GENERIC,"second reference","file.png",0,false))))
        dao.storePage("c",NodusStream.CHANGES,"0",null,"3","3",false,notes.map { NodusSnapshot("c",NodusResourceType.NOTE,it.id,it.revision,NodusJson.encode(V2Note.serializer(),it).toByteArray(),false) },emptyList())
        assertTrue(NodusProjection(db,"c",bytes).project().blocked.isEmpty())
    }
    @After fun close(){db.close();directory.deleteRecursively()}

    @Test fun exactRelativeGrammarRejectsAuthorityEncodingQueriesAndLocalPaths() {
        assertEquals("shared",NodusLocalAssets.blobId(destination))
        for(value in listOf("https://notes.example$destination","//$destination","$destination?token=x","$destination#x","/api/v2/blobs/%73hared/content","/api/v2/blobs/../content","file:///private/key","content://private/1","data:image/svg+xml,<svg/>","/api/v2/blobs/shared/content/"))
            assertNull(value,NodusLocalAssets.blobId(value))
    }

    @Test fun verifiedImageAndFileUseOnlyOwnNoteMembershipAndKeepSourceExact():Unit=runBlocking {
        val one=localId("one");val two=localId("two")
        val asset=assets().resolve(one,destination,true)
        assertEquals("realm",asset.binding.realmId);assertEquals("https://notes.example/",asset.binding.origin)
        assertArrayEquals(payload,assets().open(asset).use { it.readBytes() })
        assertThrows(Exception::class.java){runBlocking{assets().resolve(two,destination,true)}}
        assertArrayEquals(payload,assets().open(assets().resolve(two,destination,false)).use { it.readBytes() })
        assertThrows(Exception::class.java){runBlocking{assets().resolve(999,destination,true)}}
        assertThrows(Exception::class.java){runBlocking{assets().resolve(one,"/api/v2/blobs/not-attached/content",true)}}
        assertEquals(source,db.noteDao.getById(one).first()!!.content)
    }

    @Test fun detachOneSharedReferenceInvalidatesOldHandleWithoutDeletingBytesOrOtherMembership():Unit=runBlocking {
        val one=localId("one");val two=localId("two")
        val handle=assets().resolve(one,destination,true)
        val note=db.noteDao.getById(one).first()!!
        db.noteDao.update(note.copy(attachments=emptyList()).toEntity())
        assertThrows(Exception::class.java){runBlocking{assets().open(handle)}}
        assertArrayEquals(payload,assets().open(assets().resolve(two,destination,false)).use { it.readBytes() })
        assertArrayEquals(payload,bytes.file(blob.id).readBytes())
        assertEquals(source,db.noteDao.getById(one).first()!!.content)
    }

    @Test fun databaseReopenAndInactiveConnectionStillRenderVerifiedOfflineBytes():Unit=runBlocking {
        val id=localId("one")
        db.close();openDatabase()
        assertNull(dao.integration()!!.activeConnectionId)
        val asset=assets().resolve(id,destination,true)
        assertArrayEquals(payload,assets().open(asset).use { it.readBytes() })
    }

    @Test fun connectionSwitchNeverReusesAnOldHandleForACollidingBlobId():Unit=runBlocking {
        val asset=assets().resolve(localId("one"),destination,true)
        dao.createConnection(NodusConnection("other","https://other.example/","owner-other","device","other-epoch",realmId="other-realm"))
        dao.putIntegration(NodusIntegrationState(configuredConnectionId="other",origin="https://other.example/"))
        assertThrows(Exception::class.java){runBlocking{assets().open(asset)}}
        assertArrayEquals(payload,bytes.file(blob.id).readBytes())
    }

    @Test fun changedOrMissingOwnedBytesNeverRenderAndRetainedMappingIsNotCleared():Unit=runBlocking {
        val id=localId("one")
        val file=bytes.file(blob.id)
        file.setWritable(true);file.writeBytes(ByteArray(payload.size){9})
        assertThrows(Exception::class.java){runBlocking{assets().resolve(id,destination,true)}}
        assertNotNull(dao.blob("c","shared")!!.sourceUri)
        file.delete()
        assertThrows(Exception::class.java){runBlocking{assets().resolve(id,destination,true)}}
        assertNotNull(dao.blob("c","shared")!!.sourceUri)
    }

    private fun picker()=NodusMarkdownAttachments(db,NodusAppBridge(db){null},assets())
    @Test fun pickerSourceOnlyEditPreservesEveryUnrelatedFieldAndExactOutsideRangeBytes():Unit=runBlocking {
        val id=localId("one")
        val original=db.noteDao.getById(id).first()!!
        db.noteDao.update(original.copy(taskList=listOf(org.qosp.notes.data.model.NoteTask(99,"inactive",true,"inactive-key"))).toEntity())
        val before=db.noteDao.getById(id).first()!!
        val choice=picker().choices(id).single()
        assertTrue(choice.image)
        val range=NodusSourceRange(id,before.content,0,0)
        val inserted=picker().insert(range,choice,true)
        val after=db.noteDao.getById(id).first()!!
        assertEquals(before.copy(content=inserted,modifiedDate=after.modifiedDate),after)
        assertTrue(inserted.endsWith(source));assertArrayEquals(source.toByteArray(),inserted.takeLast(source.length).toByteArray())
        assertEquals("![alt metadata](/api/v2/blobs/shared/content)",inserted.removeSuffix(source))
        assertEquals("ref-one",choice.binding.attachmentId)
        assertFalse(picker().choices(localId("two")).single().image) // Same bytes, but this ref is generic.
    }
    @Test fun sourceCasInsertionKeepsBomTitleAndExactRawSource():Unit=runBlocking {
        val id=localId("one")
        val title="\uFEFF\uFEFFtitle e\u0301 🌲";val content="\uFEFFsource\r\n\t\u0000tail  "
        assertEquals("UTF-8",db.noteDao.textEncoding())
        db.noteDao.patchEditorText(id,title.toByteArray(),content.toByteArray(),100)
        val before=db.noteDao.getById(id).first()!!
        val choice=picker().choices(id).single()
        val inserted=picker().insert(NodusSourceRange(id,content,content.length,content.length),choice,false)
        val after=db.noteDao.getById(id).first()!!
        assertEquals(title,after.title);assertEquals(inserted,after.content)
        assertArrayEquals(content.toByteArray(),after.content.take(content.length).toByteArray())
        assertEquals(before.copy(content=inserted,modifiedDate=after.modifiedDate),after)
    }
    @Test fun sourceCasRejectsLegacySelectionBeforeSourceOrNormalizerWrite():Unit=runBlocking {
        val id=localId("one")
        val original=db.noteDao.getById(id).first()!!
        db.noteDao.update(original.copy(taskList=listOf(org.qosp.notes.data.model.NoteTask(9,"missing task key",false))).toEntity())
        val raw="\uFEFF\uFEFFsource e\u0301 🌲\r\n\t\u0000tail  "
        db.noteDao.patchEditorText(id,raw.toByteArray(),raw.toByteArray(),100)
        val before=db.noteDao.getById(id).first()!!
        val captures=dao.captures("c");val integration=dao.integration();val tracking=dao.tracking("c",dao.mappingByWire("c",NodusResourceType.NOTE,"one")!!.mappingId)
        val choice=picker().choices(id).single()
        val wrongProvider=NodusMarkdownAttachments(db,NodusAppBridge(db,{false}){null},assets())
        val result=runCatching{wrongProvider.insert(NodusSourceRange(id,raw,raw.length,raw.length),choice,false)}
        assertEquals(before,db.noteDao.getById(id).first())
        assertEquals(captures,dao.captures("c"));assertEquals(integration,dao.integration())
        val afterTracking=dao.tracking("c",dao.mappingByWire("c",NodusResourceType.NOTE,"one")!!.mappingId)!!
        assertEquals(tracking!!.copy(baseBody=null),afterTracking.copy(baseBody=null));assertArrayEquals(tracking.baseBody,afterTracking.baseBody)
        assertEquals("nodus_storage_selection_changed",result.exceptionOrNull()?.message)
    }
    @Test fun pickerRechecksCurrentSourceAndCredentialEpochBeforeAnyMutation():Unit=runBlocking {
        val id=localId("one");val choice=picker().choices(id).single()
        val before=db.noteDao.getById(id).first()!!
        db.noteDao.update(before.copy(content="new source  \n").toEntity())
        assertThrows(IllegalArgumentException::class.java){runBlocking{picker().insert(NodusSourceRange(id,source,0,0),choice,false)}}
        assertEquals("new source  \n",db.noteDao.getById(id).first()!!.content)
        dao.rotateCredentialEpoch("c","epoch","new-epoch")
        assertThrows(IllegalArgumentException::class.java){runBlocking{picker().insert(NodusSourceRange(id,"new source  \n",0,0),choice,false)}}
        assertEquals("new source  \n",db.noteDao.getById(id).first()!!.content)
    }
    @Test fun pickerDoesNotUseAnotherSharedBlobAliasAfterTheChosenReferenceIsDetached():Unit=runBlocking {
        val old=NodusJson.decode(V2Note.serializer(),wireString(dao.snapshot("c",NodusResourceType.NOTE,"one")!!.body))
        val note=old.copy(revision="4",attachments=old.attachments+V2Attachment("same-note-alias","shared",AttachmentKind.IMAGE,"second alias","second.png",1,false))
        dao.storeCanonicalRead(NodusSnapshot("c",NodusResourceType.NOTE,"one","4",NodusJson.encode(V2Note.serializer(),note).toByteArray(),false))
        assertTrue(NodusProjection(db,"c",bytes).project().blocked.isEmpty())
        val id=localId("one");val choice=picker().choices(id).single{it.binding.attachmentId=="same-note-alias"}
        val detached=note.copy(revision="5",attachments=note.attachments.map{if(it.id=="same-note-alias")it.copy(deleted=true)else it})
        dao.storeCanonicalRead(NodusSnapshot("c",NodusResourceType.NOTE,"one","5",NodusJson.encode(V2Note.serializer(),detached).toByteArray(),false))
        assertThrows(Exception::class.java){runBlocking{picker().insert(NodusSourceRange(id,source,0,0),choice,true)}}
        assertEquals(source,db.noteDao.getById(id).first()!!.content)
        assertArrayEquals(payload,assets().open(assets().resolve(id,destination,true,"ref-one")).use{it.readBytes()})
    }
    @Test fun sourceInsertionEscapesLabelsWithoutTouchingOutsideUnicodeWhitespaceOrLineEndings() {
        val choice=NodusMarkdownAttachment(NodusAssetBinding("c","https://notes.example/","realm",1,"one","ref-one","shared"),"epoch","device","2","</a>\n\n[]!*_","", "0".repeat(64),"1",true)
        val original=" \tpré 🌲\r\nleft target right  \n"
        val start=original.indexOf("target");val end=start+6
        val inserted=NodusMarkdownAttachments.insertSource(NodusSourceRange(1,original,start,end),choice,false)
        assertArrayEquals(original.substring(0,start).toByteArray(),inserted.substring(0,start).toByteArray())
        assertArrayEquals(original.substring(end).toByteArray(),inserted.takeLast(original.length-end).toByteArray())
        val file=NodusMarkdownAttachments.insertSource(NodusSourceRange(1,"",0,0),choice,false)
        val link=org.commonmark.parser.Parser.builder().build().parse(file).firstChild.firstChild as org.commonmark.node.Link
        assertEquals(choice.destination,link.destination)
        val label=StringBuilder()
        link.accept(object:org.commonmark.node.AbstractVisitor(){override fun visit(text:org.commonmark.node.Text){label.append(text.literal)}})
        assertEquals(choice.fileName,label.toString())
        val emoji=original.indexOf("🌲")
        assertThrows(IllegalArgumentException::class.java){NodusMarkdownAttachments.insertSource(NodusSourceRange(1,original,emoji+1,emoji+1),choice,false)}
        assertThrows(IllegalArgumentException::class.java){NodusMarkdownAttachments.insertSource(NodusSourceRange(1,original,0,0),choice.copy(image=false),true)}
    }
    @Test fun svgOrMislabeledActiveBytesRemainDownloadableButNeverBecomeInlineImages():Unit=runBlocking {
        val unsafe="<svg xmlns=\"http://www.w3.org/2000/svg\"><script>not executed</script></svg>".toByteArray()
        val stored=bytes.install({ByteArrayInputStream(unsafe)})
        val metadata=V2Blob("unsafe",stored.size,stored.sha256,"image/png",BlobState.READY,"4","2000-01-01T00:00:00Z")
        dao.addMappings("c",listOf(NodusMapping("c","unsafe-map",NodusResourceType.BLOB,"","unsafe","unsafe-local",null)))
        dao.storeBlobMetadata(NodusSnapshot("c",NodusResourceType.BLOB,"unsafe","4",NodusJson.encode(V2Blob.serializer(),metadata).toByteArray(),false))
        dao.storeReadiness(NodusBlobTransfer("c","unsafe",stored.size,stored.sha256,bytes.file(stored.id).toURI().toString(),NodusReadiness.AVAILABLE,null),emptyList())
        val old=NodusJson.decode(V2Note.serializer(),wireString(dao.snapshot("c",NodusResourceType.NOTE,"one")!!.body))
        val note=old.copy(revision="5",attachments=listOf(V2Attachment("unsafe-ref","unsafe",AttachmentKind.IMAGE,"unsafe","file.svg",0,false)))
        dao.storePage("c",NodusStream.CHANGES,"3",null,"5","5",false,listOf(NodusSnapshot("c",NodusResourceType.NOTE,"one","5",NodusJson.encode(V2Note.serializer(),note).toByteArray(),false)),emptyList())
        assertTrue(NodusProjection(db,"c",bytes).project().blocked.isEmpty())
        val id=localId("one");val path="/api/v2/blobs/unsafe/content"
        assertThrows(Exception::class.java){runBlocking{assets().resolve(id,path,true)}}
        assertArrayEquals(unsafe,assets().open(assets().resolve(id,path,false)).use { it.readBytes() })
        assertFalse(picker().choices(id).single().image)
        assertThrows(IllegalArgumentException::class.java){runBlocking{picker().insert(NodusSourceRange(id,source,0,0),picker().choices(id).single(),true)}}
    }

    @Test fun inlineImageFetchHashesDiskBytesOnceAndReverifiesOnEachAccess():Unit=runBlocking {
        val id=localId("one")
        val spyBytes=spyk(bytes)
        val localAssets=NodusLocalAssets(db,spyBytes)
        val fetcher=NodusAssetFetcher(NodusAssetImage(id,destination),Options(RuntimeEnvironment.getApplication()),localAssets)
        val result=fetcher.fetch()
        assertEquals("image/png",result.mimeType)
        val fetchedBytes=result.source.use { it.source().readByteArray() }
        assertArrayEquals(payload,fetchedBytes)
        verify(exactly=1){spyBytes.openVerifiedWithProof(blob.id,blob.size,blob.sha256)}
        verify(exactly=0){spyBytes.verified(any(),any(),any())}
        verify(exactly=0){spyBytes.verify(any(),any(),any())}

        val file=bytes.file(blob.id)
        file.setWritable(true);file.writeBytes(ByteArray(payload.size){7})
        assertThrows(IOException::class.java){runBlocking{fetcher.fetch()}}
    }
}
