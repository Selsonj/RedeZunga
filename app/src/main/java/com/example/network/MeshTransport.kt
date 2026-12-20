package com.example.network

/**
 * Identity data exchanged during the Bluetooth link handshake.
 */
data class TransportPeer(
    val nodeId: String,
    val name: String,
    val deviceModel: String,
    val location: String,
    val publicKey: String
)

/**
 * Transport boundary used by the mesh engine. The engine owns protocol,
 * routing and crypto; a transport only maintains links and moves opaque
 * JSON payloads between currently connected neighbours.
 */
interface MeshTransport {
    fun start(): Boolean
    fun stop()
    fun isRunning(): Boolean

    /** Sends a packet to every connected peer except the excluded node IDs. */
    fun sendToAll(payload: String, excludePeerIds: Set<String> = emptySet()): Int

    /** Closes the link with a specific peer (for trust or policy failures). */
    fun disconnect(nodeId: String)
}
