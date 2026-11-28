package org.qosp.notes.data.sync.nodus.integration

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.qosp.notes.data.sync.nodus.NodusConfiguration
import org.qosp.notes.data.sync.nodus.NodusOrigin
import org.qosp.notes.data.sync.nodus.engine.NodusSyncProgress
import org.qosp.notes.data.sync.nodus.storage.NodusOutbox
import org.qosp.notes.data.sync.nodus.storage.NodusOutboxState

class CanonicalAttachmentDriverTest {
    private val hash="0".repeat(64)
    private fun entry(status:Int,dropped:Boolean,digest:String?=null)=buildJsonObject {
        put("status",status);put("responseDropped",dropped);digest?.let{put("bodySha256",it)}
    }
    @Test fun throttledPreflightAndRejectedAttemptWaitFullDeadlinesBeforeFirstDroppedSuccess():Unit=runBlocking {
        var now=1000L;var drains=0
        val observations=mutableListOf<JsonObject>();val pauses=mutableListOf<Long>()
        CanonicalAttachmentScenarios.waitForDroppedAttempt(drain={
            drains++
            when(drains) {
                1 -> NodusSyncProgress(0,true,retryAtMillis=4000) // PREPARED: capabilities429, no mutation attempt.
                2 -> {observations+=entry(429,false);NodusSyncProgress(0,true,retryAtMillis=7000)}
                3 -> {observations+=entry(200,true,hash);NodusSyncProgress(0,true,retryAtMillis=8000)}
                else -> error("driver_replayed_before_unknown_assertion")
            }
        },observations={observations},now={now},pause={pauses+=it;now+=it})
        assertEquals(3,drains);assertEquals(listOf(3000L,3000L),pauses);assertEquals(7000L,now)
        assertEquals(1,observations.count{it.getValue("responseDropped").jsonPrimitive.boolean})
    }
    @Test fun deliveredSuccessIsNotTreatedAsAnUnknownDrop():Unit=runBlocking {
        assertThrows(IllegalStateException::class.java){runBlocking{
            CanonicalAttachmentScenarios.waitForDroppedAttempt({NodusSyncProgress(1,false)},{listOf(entry(200,false,hash))},pause={error("must not wait")})
        }}
    }
    @Test fun rejectedUnreadBodiesDoNotCountAsCommitsOrInventDigests() {
        val events=listOf(entry(429,false),entry(200,true,hash),entry(503,false),entry(200,false,hash))
        CanonicalAttachmentScenarios.assertReplay(events,hash)
        assertThrows(AssertionError::class.java){CanonicalAttachmentScenarios.assertReplay(events.dropLast(1)+entry(200,false,"1".repeat(64)),hash)}
        assertThrows(AssertionError::class.java){CanonicalAttachmentScenarios.assertReplay(events.filter{it["responseDropped"]!=JsonPrimitive(true)},hash)}
    }
    @Test fun everyClientSendRequiresOriginalBytesIdentityAndCredentialScopeWithoutRecordingBearer() {
        val origin=NodusOrigin.parse("https://notes.example/")
        val config=NodusConfiguration(origin,"synthetic","epoch","device")
        val audit=CanonicalSendAudit(origin.toString())
        val op=NodusOutbox("c","op","op","mapping",1,"v2","PATCH","/api/v2/notes/n/attachments/a","application/json","opaque original bytes".toByteArray(),null,null,null,"device","request","epoch",NodusOutboxState.PREPARED)
        audit.verify(config,op);audit.verify(config,op.copy(state=NodusOutboxState.UNKNOWN,body=op.body!!.clone()))
        assertThrows(AssertionError::class.java){audit.verify(config,op.copy(body="changed".toByteArray()))}
        assertThrows(AssertionError::class.java){audit.verify(config,op.copy(requestId="replacement"))}
        assertThrows(AssertionError::class.java){audit.verify(NodusConfiguration(origin,"synthetic-new","new-epoch","device"),op.copy(credentialEpoch="new-epoch"))}
        assertThrows(AssertionError::class.java){audit.verify(NodusConfiguration(NodusOrigin.parse("https://other.example/"),"synthetic","epoch","device"),op)}
    }
}
