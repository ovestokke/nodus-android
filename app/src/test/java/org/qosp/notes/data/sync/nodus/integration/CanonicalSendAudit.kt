package org.qosp.notes.data.sync.nodus.integration

import org.qosp.notes.data.sync.nodus.NodusConfiguration
import org.qosp.notes.data.sync.nodus.storage.NodusOutbox
import java.util.concurrent.ConcurrentHashMap

/** Client-side assertion on EVERY send, including rejections before the server consumes
 * JSON. Never retains/prints bearers, headers or credential responses.
 */
internal class CanonicalSendAudit(private val origin:String) {
    private data class Signature(val device:String,val request:String,val epoch:String,val api:String,val method:String,val path:String,
        val contentType:String,val source:String?,val size:String?,val sha256:String?,val body:ByteArray?)
    private val signatures=ConcurrentHashMap<String,Signature>()
    private fun fail():Nothing=throw AssertionError("canonical_send_identity_or_bytes_changed")
    fun verify(config:NodusConfiguration,operation:NodusOutbox) {
        if(config.origin.toString()!=origin || config.deviceId!=operation.deviceId || config.credentialEpoch!=operation.credentialEpoch)fail()
        val signature=Signature(operation.deviceId,operation.requestId,operation.credentialEpoch,operation.apiVersion,operation.method,operation.path,
            operation.contentType,operation.sourceFileId,operation.sourceSize,operation.sourceSha256,operation.body?.clone())
        val previous=signatures.putIfAbsent("${operation.connectionId}:${operation.operationId}",signature) ?: return
        if(previous.copy(body=signature.body)!=signature || (previous.body==null)!=(signature.body==null) ||
            previous.body!=null && !previous.body.contentEquals(signature.body))fail()
    }
}
