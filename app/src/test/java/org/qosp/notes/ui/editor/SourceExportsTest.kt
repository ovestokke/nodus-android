package org.qosp.notes.ui.editor

import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.qosp.notes.data.export.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files

/** Disposable unit fixtures, not coordinated real-API evidence. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[28])
class SourceExportsTest {
    private lateinit var root:File
    private fun store()=SourceExports(File(root,"snapshots")){dir->
        java.nio.channels.FileChannel.open(dir.toPath(),java.nio.file.StandardOpenOption.READ).use{it.force(true)}
    }
    @Before fun setup(){root=Files.createTempDirectory("source-export-unit").toFile()}
    @After fun cleanup(){root.deleteRecursively()}
    @Test fun explicitProvenanceSelectsEditorBufferOrDeviceStoredSourceWithoutNormalization() {
        val editor=SourceExportInput.select(1," Room title ","last Room text\n"," live title " to " unsaved editor  \r\n")
        assertEquals(SourceProvenance.EDITOR,editor.provenance);assertEquals(" unsaved editor  \r\n",editor.source)
        assertEquals(" live title ",editor.title)
        val saved=SourceExportInput.select(1," Room title ","last Room text\n",null)
        assertEquals(SourceProvenance.ROOM,saved.provenance);assertEquals("last Room text\n",saved.source)
        assertEquals(" Room title ",saved.title)
    }
    @Test fun unicodeCrLfTabsBlankLinesTrailingSpacesAndExistingBomAreExactUtf8():Unit=runBlocking {
        val source="\uFEFF# æøå 🌲 e\u0301\r\n\tline  \r\n\r\nlast\t  "
        val input=SourceExportInput(1,"../ unchanged title ",source,SourceProvenance.EDITOR)
        val captured=store().capture(input);val output=ByteArrayOutputStream()
        store().write(captured.id){output}
        assertArrayEquals(source.toByteArray(Charsets.UTF_8),output.toByteArray())
        assertEquals(input.title,store().get(captured.id).title);assertEquals(source,store().get(captured.id).source)
        assertEquals(source, input.source)
    }
    @Test fun emptyAndNoFinalNewlineSourcesAreNotPadded():Unit=runBlocking {
        for(source in listOf("","x","\n","\r\n","  ")) {
            val snapshot=store().capture(SourceExportInput(1,"title",source,SourceProvenance.ROOM))
            val output=ByteArrayOutputStream();store().write(snapshot.id){output}
            assertArrayEquals(source.toByteArray(Charsets.UTF_8),output.toByteArray())
        }
    }
    @Test fun callbackAfterNoteSwitchUsesOnlyTheOriginalRequestSnapshot():Unit=runBlocking {
        var selected=SourceExportInput(1,"first","first raw  \r\n",SourceProvenance.EDITOR)
        val original=store().capture(selected);val session=SourceExportSession(store());session.bind(original.id)
        selected=SourceExportInput(2,"different","NEVER export this\n",SourceProvenance.ROOM)
        val output=ByteArrayOutputStream()
        assertEquals(SourceExportOutcome.EXPORTED,session.complete{output}.outcome)
        assertArrayEquals("first raw  \r\n".toByteArray(),output.toByteArray())
        assertEquals("NEVER export this\n",selected.source);assertEquals(2L,selected.noteId)
        assertEquals(original,store().get(original.id));assertNull(session.pendingId)
    }
    @Test fun recreationRestoresRequestIdWithoutRebindingOrPuttingSourceInSavedState():Unit=runBlocking {
        val snapshot=store().capture(SourceExportInput(7,"old title","retained exact\r\n ",SourceProvenance.EDITOR))
        val old=SourceExportSession(store());old.bind(snapshot.id)
        val savedId=old.pendingId
        val recreated=SourceExportSession(store());recreated.restore(savedId)
        val output=ByteArrayOutputStream()
        assertEquals(SourceExportOutcome.EXPORTED,recreated.complete{output}.outcome)
        assertArrayEquals(snapshot.source.toByteArray(),output.toByteArray())
        assertEquals(SourceProvenance.EDITOR,store().get(snapshot.id).provenance)
    }
    @Test fun cancellationDoesNotOpenDeleteOrChangeSourceSnapshot():Unit=runBlocking {
        val snapshot=store().capture(SourceExportInput(1,"title","keep  ",SourceProvenance.ROOM))
        val before=File(root,"snapshots/${snapshot.id}.json").readBytes()
        val session=SourceExportSession(store());session.bind(snapshot.id)
        val result=session.complete(null)
        assertEquals(SourceExportOutcome.CANCELLED,result.outcome);assertEquals(snapshot.id,result.requestId)
        assertEquals(snapshot,store().get(snapshot.id));assertArrayEquals(before,File(root,"snapshots/${snapshot.id}.json").readBytes())
    }
    @Test fun partialWriteFailureRetainsInputAndSnapshotAndDoesNotRetryCleanup():Unit=runBlocking {
        val input=SourceExportInput(1,"title","original source  \r\n",SourceProvenance.EDITOR)
        val snapshot=store().capture(input);val session=SourceExportSession(store());session.bind(snapshot.id)
        val partial=ByteArrayOutputStream();var opens=0;var closes=0
        val result=session.complete {
            opens++
            object:OutputStream(){
                override fun write(value:Int){if(partial.size()==4)throw IOException("synthetic_provider_failure");partial.write(value)}
                override fun close(){closes++}
            }
        }
        assertEquals(SourceExportOutcome.WRITE_FAILED,result.outcome)
        assertEquals(1,opens);assertEquals(1,closes);assertEquals(4,partial.size())
        assertEquals(input.source,store().get(snapshot.id).source);assertEquals("original source  \r\n",input.source)
        // No provider delete/truncate/reopen capability is supplied to the session.
    }
    @Test fun missingUnsupportedOrCorruptSnapshotNeverOpensDestinationOrFallsBack():Unit=runBlocking {
        val snapshot=store().capture(SourceExportInput(1,"title","raw",SourceProvenance.ROOM))
        val file=File(root,"snapshots/${snapshot.id}.json");file.setWritable(true)
        val future=file.readText().replace("\"schema\":1","\"schema\":2");file.writeText(future)
        var opens=0;val session=SourceExportSession(store());session.restore(snapshot.id)
        assertEquals(SourceExportOutcome.UNAVAILABLE,session.complete{opens++;ByteArrayOutputStream()}.outcome)
        assertEquals(0,opens);assertEquals(future,file.readText())
        val missing=SourceExportSession(store());missing.restore("../other")
        assertEquals(SourceExportOutcome.UNAVAILABLE,missing.complete{opens++;ByteArrayOutputStream()}.outcome)
        assertEquals(0,opens)
        file.writeText(future.replace("\"schema\":2","\"schema\":1").replace("\"source\":\"raw\"","\"source\":\"tampered\""))
        val corrupt=SourceExportSession(store());corrupt.restore(snapshot.id)
        assertEquals(SourceExportOutcome.UNAVAILABLE,corrupt.complete{opens++;ByteArrayOutputStream()}.outcome)
        assertEquals(0,opens)
    }
    @Test fun backupEvidenceAndAbsentRequestBindingNeverTriggerDestinationWrites():Unit=runBlocking {
        val snapshot=store().capture(SourceExportInput(1,"title","keep raw",SourceProvenance.ROOM))
        val backup=File(root,"snapshots/${snapshot.id}.json.bak");backup.writeText("retained recovery evidence")
        var opens=0;val session=SourceExportSession(store());session.bind(snapshot.id)
        assertEquals(SourceExportOutcome.UNAVAILABLE,session.complete{opens++;ByteArrayOutputStream()}.outcome)
        assertEquals("retained recovery evidence",backup.readText());assertEquals(0,opens)
        val absent=SourceExportSession(store())
        assertEquals(SourceExportOutcome.UNAVAILABLE,absent.complete{opens++;ByteArrayOutputStream()}.outcome)
        assertEquals(0,opens)
    }
    @Test fun providerOpenAndCloseFailuresDoNotReportSuccessOrDiscardSnapshot():Unit=runBlocking {
        val snapshot=store().capture(SourceExportInput(1,"title","unchanged",SourceProvenance.EDITOR))
        for(failOnClose in listOf(false,true)) {
            var opens=0;val session=SourceExportSession(store());session.bind(snapshot.id)
            val result=session.complete {
                opens++;if(!failOnClose)throw IOException("synthetic_open_failure")
                object:ByteArrayOutputStream(){override fun close(){throw IOException("synthetic_close_failure")}}
            }
            assertEquals(SourceExportOutcome.WRITE_FAILED,result.outcome);assertEquals(1,opens)
            assertEquals(snapshot,store().get(snapshot.id))
        }
    }
    @Test fun invalidUnpairedUnicodeFailsInsteadOfEncodingReplacementBytes():Unit=runBlocking {
        for(source in listOf("\uD800","\uDC00","before\uD800after")) {
            assertThrows(java.nio.charset.CharacterCodingException::class.java){runBlocking{store().capture(SourceExportInput(1,"title",source,SourceProvenance.EDITOR))}}
        }
        assertTrue(File(root,"snapshots").listFiles().orEmpty().isEmpty())
    }
    @Test fun onlySuggestedBasenameIsSanitizedAndUnicodeBoundariesRemainIntact() {
        val title="../\\bad\n\t\u0000 title🌲 "
        val name=SourceExports.basename(title)
        assertTrue(name.endsWith(".md"));assertFalse(name.any{it=='/' || it=='\\' || it.isISOControl()})
        assertEquals("../\\bad\n\t\u0000 title🌲 ",title)
        assertEquals("note.md",SourceExports.basename(".."));assertEquals("note.md",SourceExports.basename("  "))
        val long=SourceExports.basename("🌲".repeat(150));assertEquals(120,long.removeSuffix(".md").codePointCount(0,long.length-3))
        SourceExports.utf8(long) // No truncated surrogate pair.
    }
}
