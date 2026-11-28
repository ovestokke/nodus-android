package org.qosp.notes.data.sync.nodus.integration

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.StandardProtocolFamily
import java.net.ProtocolFamily
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CanonicalFixtureIpcTest {
    @Test fun cliBackedControlsAllowOneRealSixtySecondRetryWithinServerDeadline() {
        assertEquals(120L,CanonicalFixture.timeoutSeconds("seed"))
        for(command in listOf("attach_ref","verify_note","verify_blob"))assertEquals(90L,CanonicalFixture.timeoutSeconds(command))
        for(command in listOf("issue_pairing","drop_response","revoke_client","observations","shutdown"))assertEquals(15L,CanonicalFixture.timeoutSeconds(command))
    }
    @Test fun hostJvmUnixSocketUsesBoundedCorrelatedJsonWithoutAnHttpControlRoute() {
        assumeTrue(System.getProperty("os.name").orEmpty().startsWith("Linux"))
        val dir=Files.createTempDirectory("nodus-fixture-ipc")
        val socket=dir.resolve("control.sock")
        val executor=Executors.newSingleThreadExecutor()
        try {
            val listener=ServerSocketChannel::class.java.getMethod("open",ProtocolFamily::class.java)
                .invoke(null,StandardProtocolFamily.valueOf("UNIX")) as ServerSocketChannel
            listener.use { server ->
                server.bind(CanonicalFixture.unixAddress(socket))
                Files.setPosixFilePermissions(socket,PosixFilePermissions.fromString("rw-------"))
                val serving=executor.submit {
                    server.accept().use { channel ->
                        val request=Json.parseToJsonElement(Channels.newInputStream(channel).bufferedReader().readLine()).jsonObject
                        assertEquals("observations",request.getValue("command").jsonPrimitive.content)
                        val reply=buildJsonObject {
                            put("id",request.getValue("id"));put("ok",true);put("data",buildJsonObject {put("verified",true)})
                        }.toString()+"\n"
                        Channels.newOutputStream(channel).write(reply.toByteArray())
                    }
                }
                assertTrue(CanonicalFixture.exchange(socket,"observations").getValue("verified").jsonPrimitive.boolean)
                serving.get(3,TimeUnit.SECONDS)
            }
        } finally {executor.shutdownNow();dir.toFile().deleteRecursively()}
    }
}
