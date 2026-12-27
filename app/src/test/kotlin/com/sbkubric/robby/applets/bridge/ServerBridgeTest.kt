package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.core.applets.CallApplet
import com.sbkubric.robby.core.applets.ExternalModuleApplet
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.security.cert.CertificateFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ServerBridgeTest {
    @Test
    fun `the phone catalog supports incoming bridges and preserves Telegram`() {
        val catalog = ServerBridge.catalog
        assertEquals(CallApplet.INCOMING, catalog.action(ExternalModuleApplet.BRIDGE)?.liveTriggerId)
        assertEquals("telegram", catalog.appletOf("telegram.send")?.id)
    }

    @Test
    fun `a bridge that closes hears out what is in its queue but does not wait for a closed one`() = runBlocking {
        val events = Channel<() -> Unit>(Channel.UNLIMITED)
        val heard = mutableListOf<Int>()
        repeat(3) { events.trySend { heard += it } }
        val worker = launch { for (event in events) event() }
        withTimeout(2_000) { events.awaitHandled() }
        assertEquals(listOf(0, 1, 2), heard)
        events.close()
        withTimeout(2_000) { events.awaitHandled() }
        worker.join()
    }

    @Test
    fun `native TLS receives the platform trust anchors in readable PEM format`() {
        val folder = Files.createTempDirectory("robby-ca").toFile()
        try {
            val bundle = ServerBridge.trustFile(folder)
            val certificates = bundle.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
            assertTrue(certificates.isNotEmpty())
            assertEquals(folder, bundle.parentFile)
            assertTrue(bundle.readText().startsWith("-----BEGIN CERTIFICATE-----"))
        } finally {
            folder.deleteRecursively()
        }
    }
}
