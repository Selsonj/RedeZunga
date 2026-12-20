package com.example.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class MeshPacketType(val wire: String) {
    DATA("DATA"),
    ACK("ACK"),
    PRESENCE("PRESENCE");

    companion object {
        fun fromWire(value: String): MeshPacketType? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * Single envelope used by every transport in Rede Zunga v1.
 *
 * Immutable fields (source, payload, signature context, etc.) are covered by the
 * signature. Routing fields (ttl, hopCount, routePath, visitedNodes) are mutable
 * and are never part of the signed data.
 */
data class MeshPacket(
    val version: Int = PROTOCOL_VERSION,
    val type: MeshPacketType,
    val id: String = UUID.randomUUID().toString(),
    val sourceId: String,
    val senderName: String,
    val destinationId: String,
    val isGroup: Boolean = false,
    val groupId: String? = null,
    val groupName: String? = null,
    val payloadType: String = "TEXT",
    val payload: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val ttl: Int = DEFAULT_TTL,
    val hopCount: Int = 0,
    val routePath: List<String> = listOf(sourceId),
    val visitedNodes: List<String> = listOf(sourceId),
    val ackForId: String = "",
    val encryption: String = ENCRYPTION_NONE,
    val nonce: String = "",
    val ephemeralPublicKey: String = "",
    val senderPublicKey: String = "",
    val signature: String = ""
) {
    /**
     * Deterministic string covering every immutable field. Fields are length
     * prefixed to make collisions from concatenation impossible.
     */
    fun immutableSignableString(): String = buildString {
        append(SIG_CONTEXT)
        listOf(
            version.toString(),
            type.wire,
            id,
            sourceId,
            senderName,
            destinationId,
            isGroup.toString(),
            groupId.orEmpty(),
            groupName.orEmpty(),
            payloadType,
            payload,
            timestamp.toString(),
            ackForId,
            encryption,
            nonce,
            ephemeralPublicKey,
            senderPublicKey
        ).forEach { value ->
            append('|')
            append(value.length)
            append(':')
            append(value)
        }
    }

    fun bumpForForward(relayNodeId: String): MeshPacket = copy(
        ttl = ttl - 1,
        hopCount = hopCount + 1,
        routePath = routePath + relayNodeId,
        visitedNodes = (visitedNodes + relayNodeId).distinct()
    )

    companion object {
        const val PROTOCOL_VERSION = 1
        const val DEFAULT_TTL = 5
        const val ENCRYPTION_NONE = "NONE"
        const val ENCRYPTION_ECDH_AESGCM = "ECDH-AESGCM"
        const val SIG_CONTEXT = "ZungaMesh-v1"
    }
}

object MeshPacketCodec {
    fun encode(packet: MeshPacket): String = toJson(packet).toString()

    fun toJson(packet: MeshPacket): JSONObject = JSONObject().apply {
        put("v", packet.version)
        put("type", packet.type.wire)
        put("id", packet.id)
        put("sourceId", packet.sourceId)
        put("senderName", packet.senderName)
        put("destinationId", packet.destinationId)
        put("isGroup", packet.isGroup)
        put("groupId", packet.groupId.orEmpty())
        put("groupName", packet.groupName.orEmpty())
        put("payloadType", packet.payloadType)
        put("payload", packet.payload)
        put("timestamp", packet.timestamp)
        put("ttl", packet.ttl)
        put("hopCount", packet.hopCount)
        put("routePath", JSONArray(packet.routePath))
        put("visitedNodes", JSONArray(packet.visitedNodes))
        put("ackForId", packet.ackForId)
        put("encryption", packet.encryption)
        put("nonce", packet.nonce)
        put("ephemeralPublicKey", packet.ephemeralPublicKey)
        put("senderPublicKey", packet.senderPublicKey)
        put("signature", packet.signature)
    }

    fun decode(json: String): MeshPacket? = runCatching {
        val obj = JSONObject(json)
        val version = obj.optInt("v", -1)
        if (version != MeshPacket.PROTOCOL_VERSION) return null
        val type = MeshPacketType.fromWire(obj.optString("type")) ?: return null
        val id = obj.optString("id")
        val sourceId = obj.optString("sourceId")
        val destinationId = obj.optString("destinationId")
        if (id.isBlank() || sourceId.isBlank() || destinationId.isBlank()) return null
        val visited = obj.optJSONArray("visitedNodes")?.let { arr ->
            (0 until arr.length()).mapNotNull { index ->
                arr.optString(index).takeIf { it.isNotBlank() }
            }
        }.orEmpty()
        val route = obj.optJSONArray("routePath")?.let { arr ->
            (0 until arr.length()).mapNotNull { index ->
                arr.optString(index).takeIf { it.isNotBlank() }
            }
        }.orEmpty()
        MeshPacket(
            version = version,
            type = type,
            id = id,
            sourceId = sourceId,
            senderName = obj.optString("senderName"),
            destinationId = destinationId,
            isGroup = obj.optBoolean("isGroup", false),
            groupId = obj.optString("groupId").takeIf { it.isNotBlank() },
            groupName = obj.optString("groupName").takeIf { it.isNotBlank() },
            payloadType = obj.optString("payloadType", "TEXT"),
            payload = obj.optString("payload"),
            timestamp = obj.optLong("timestamp"),
            ttl = obj.optInt("ttl", 0),
            hopCount = obj.optInt("hopCount", 0),
            routePath = route,
            visitedNodes = visited,
            ackForId = obj.optString("ackForId"),
            encryption = obj.optString("encryption", MeshPacket.ENCRYPTION_NONE),
            nonce = obj.optString("nonce"),
            ephemeralPublicKey = obj.optString("ephemeralPublicKey"),
            senderPublicKey = obj.optString("senderPublicKey"),
            signature = obj.optString("signature")
        )
    }.getOrNull()
}
