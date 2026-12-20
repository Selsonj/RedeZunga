package com.example

import com.example.protocol.MeshPacket
import com.example.protocol.MeshPacketCodec
import com.example.protocol.MeshPacketType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MeshPacketTest {

    private fun samplePacket() = MeshPacket(
        type = MeshPacketType.DATA,
        id = "msg-1",
        sourceId = "node-A",
        senderName = "Alice",
        destinationId = "node-B",
        payload = "payload-data",
        timestamp = 1_700_000_000_000L,
        ttl = 5,
        hopCount = 1,
        routePath = listOf("node-A"),
        visitedNodes = listOf("node-A"),
        encryption = MeshPacket.ENCRYPTION_ECDH_AESGCM,
        nonce = "nonce",
        ephemeralPublicKey = "ephemeral",
        senderPublicKey = "public-key",
        signature = "signature"
    )

    @Test
    fun roundTripPreservesAllFields() {
        val original = samplePacket()
        val decoded = MeshPacketCodec.decode(MeshPacketCodec.encode(original))
        assertEquals(original, decoded)
    }

    @Test
    fun bumpForForwardOnlyChangesRoutingFields() {
        val original = samplePacket()
        val forwarded = original.bumpForForward("node-R")
        assertEquals(4, forwarded.ttl)
        assertEquals(2, forwarded.hopCount)
        assertEquals(listOf("node-A", "node-R"), forwarded.routePath)
        assertEquals(listOf("node-A", "node-R"), forwarded.visitedNodes)
        assertEquals(original.immutableSignableString(), forwarded.immutableSignableString())
    }

    @Test
    fun signableStringChangesWhenImmutableFieldChanges() {
        val original = samplePacket()
        val tampered = original.copy(payload = "other-payload")
        assertFalse(original.immutableSignableString() == tampered.immutableSignableString())
    }

    @Test
    fun signableStringIsDeterministicAcrossVariants() {
        val original = samplePacket()
        val routed = original.copy(ttl = 1, hopCount = 4, routePath = listOf("A", "B"), visitedNodes = listOf("A", "B"))
        assertEquals(original.immutableSignableString(), routed.immutableSignableString())
    }

    @Test
    fun rejectsInvalidJsonAndUnknownVersion() {
        assertNull(MeshPacketCodec.decode("not-json"))
        assertNull(MeshPacketCodec.decode("""{"v":2,"type":"DATA","id":"x","sourceId":"a","destinationId":"b"}"""))
        assertNull(MeshPacketCodec.decode("""{"v":1,"type":"NOPE","id":"x","sourceId":"a","destinationId":"b"}"""))
    }

    @Test
    fun decodesOptionalGroupFields() {
        val groupPacket = samplePacket().copy(
            isGroup = true,
            groupId = "group-1",
            groupName = "Mercado",
            destinationId = "group-1",
            encryption = MeshPacket.ENCRYPTION_NONE,
            nonce = "",
            ephemeralPublicKey = ""
        )
        val decoded = MeshPacketCodec.decode(MeshPacketCodec.encode(groupPacket))
        assertNotNull(decoded)
        assertTrue(decoded!!.isGroup)
        assertEquals("group-1", decoded.groupId)
        assertEquals("Mercado", decoded.groupName)
    }
}
