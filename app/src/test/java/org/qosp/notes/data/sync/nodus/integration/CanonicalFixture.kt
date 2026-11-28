package org.qosp.notes.data.sync.nodus.integration

import kotlinx.serialization.json.*
import org.qosp.notes.data.sync.nodus.NodusOrigin
import java.io.ByteArrayOutputStream
import java.net.StandardProtocolFamily
import java.net.SocketAddress
import java.net.ProtocolFamily
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class CanonicalFixtureControlFailure(val code:String):AssertionError("canonical_fixture_$code")

/** Host-JVM-only private IPC. Never compiled into the application or instrumentation APK. */
internal class CanonicalFixture(directory: Path) {
    private val directory = directory.toAbsolutePath().normalize()
    private val manifest: JsonObject
    val origin: NodusOrigin
    val ca: X509Certificate
    init {
        require(this.directory == this.directory.toRealPath() && Files.isDirectory(this.directory,NOFOLLOW_LINKS))
        require(Files.getPosixFilePermissions(this.directory) == PosixFilePermissions.fromString("rwx------"))
        val runtime = privateFile("runtime.json",65536)
        manifest = Json.parseToJsonElement(Files.readString(runtime)).jsonObject
        require(manifest.keys == setOf("schema","fixtureId","origin","caFile","control","pid"))
        require(manifest.getValue("schema").jsonPrimitive.content == "nodus.android-fixture/v1")
        require(manifest.getValue("fixtureId").jsonPrimitive.content.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        require(manifest.getValue("caFile").jsonPrimitive.content == "ca.pem" && manifest.getValue("control").jsonPrimitive.content == "control.sock")
        origin = NodusOrigin.parse(manifest.getValue("origin").jsonPrimitive.content)
        require(origin.url.host == "127.0.0.1")
        ca = Files.newInputStream(privateFile("ca.pem",65536)).use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
    }
    private fun privateFile(name: String, limit: Long): Path = directory.resolve(name).also {
        require(Files.isRegularFile(it,NOFOLLOW_LINKS) && Files.size(it)<=limit)
        require(Files.getPosixFilePermissions(it) == PosixFilePermissions.fromString("rw-------"))
    }

    fun call(command: String, fields: Map<String,String> = emptyMap()): JsonObject {
        require(command in setOf("issue_pairing","seed","verify_blob","observations","shutdown","attach_ref","verify_note","drop_response","revoke_client"))
        require(fields.keys.all { it in when(command) {
            "issue_pairing"->setOf("label");"seed"->setOf("scenario");"verify_blob"->setOf("blobId")
            "attach_ref"->setOf("noteId","blobId","kind","fileName","description");"verify_note"->setOf("noteId")
            "drop_response"->setOf("deviceId","method","path");"revoke_client"->setOf("tokenId")
            "observations"->setOf("deviceId","method","path");else->emptySet()
        }} )
        try {
            return exchange(directory.resolve("control.sock"),command,fields)
        } catch (_: Exception) { throw AssertionError("canonical_fixture_control_failed") }
    }

    companion object {
        // Android's unit-test compile bootclasspath omits these JDK APIs. This bridge
        // invokes the HOST JDK 17+ APIs only; it must never enter an Android artifact.
        internal fun unixAddress(path: Path): SocketAddress = Class.forName("java.net.UnixDomainSocketAddress")
            .getMethod("of",Path::class.java).invoke(null,path) as SocketAddress
        private fun openUnixChannel(): SocketChannel = SocketChannel::class.java.getMethod("open",ProtocolFamily::class.java)
            .invoke(null,StandardProtocolFamily.valueOf("UNIX")) as SocketChannel

        internal fun timeoutSeconds(command:String):Long=when(command) {
            "seed"->120L
            "attach_ref","verify_note","verify_blob"->90L
            else->15L
        }
        internal fun exchange(socket: Path, command: String, fields: Map<String,String> = emptyMap()): JsonObject {
            require(!Files.isSymbolicLink(socket) && Files.getPosixFilePermissions(socket) == PosixFilePermissions.fromString("rw-------"))
            val id = UUID.randomUUID().toString()
            val request = buildJsonObject { put("id",id);put("command",command);fields.forEach { (key,value)->put(key,value) } }.toString().plus("\n").toByteArray()
            require(request.size<=8192)
            val deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(timeoutSeconds(command))
            fun waitForIo() { require(System.nanoTime()<deadline) { "fixture_deadline" };Thread.sleep(5) }
            openUnixChannel().use { channel ->
                channel.configureBlocking(false)
                channel.connect(unixAddress(socket))
                while(!channel.finishConnect()) waitForIo()
                val outgoing=ByteBuffer.wrap(request)
                while(outgoing.hasRemaining()) { if(channel.write(outgoing)==0)waitForIo() }
                val input=ByteBuffer.allocate(8192)
                val response=ByteArrayOutputStream()
                while(true) {
                    val count=channel.read(input)
                    require(count>=0) { "fixture_response_incomplete" }
                    if(count==0) {waitForIo();continue}
                    input.flip()
                    while(input.hasRemaining()) {
                        val byte=input.get().toInt() and 255
                        if(byte==10) {
                            val envelope=Json.parseToJsonElement(response.toString(Charsets.UTF_8)).jsonObject
                            require(envelope.getValue("id").jsonPrimitive.content==id)
                            if(!envelope.getValue("ok").jsonPrimitive.boolean) {
                                val code=envelope["error"]?.jsonObject?.get("code")?.jsonPrimitive?.contentOrNull
                                throw CanonicalFixtureControlFailure(code?.takeIf{it in setOf("cli_deadline_exceeded","cli_operation_failed")} ?: "control_rejected")
                            }
                            return envelope.getValue("data").jsonObject
                        }
                        require(response.size()<262144)
                        response.write(byte)
                    }
                    input.clear()
                }
            }
        }
    }
}
