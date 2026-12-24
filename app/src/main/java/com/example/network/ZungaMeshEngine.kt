package com.example.network

import android.content.Context
import android.util.Log
import com.example.data.database.GroupEntity
import com.example.data.database.MessageEntity
import com.example.data.database.PeerEntity
import com.example.data.database.ZungaDatabase
import com.example.network.transport.BluetoothMeshTransport
import com.example.protocol.MeshPacket
import com.example.protocol.MeshPacketCodec
import com.example.protocol.MeshPacketType
import com.example.protocol.PacketDeduplicator
import com.example.security.IdentityStore
import com.example.security.MeshCrypto
import com.example.security.PeerKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * v1 mesh engine: identity, signed envelope validation, E2EE for direct
 * messages, multi-hop flooding with TTL/duplicate protection, store-and-forward
 * for the local sender, end-to-end ACK and periodic retry.
 */
class ZungaMeshEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val database: ZungaDatabase,
    private val identityStore: IdentityStore
) {
    private val tag = "ZungaMeshEngine"
    private val peerKeyStore = PeerKeyStore(context)
    private val deduplicator = PacketDeduplicator(maxEntries = 2048, ttlMs = 15 * 60 * 1000L)
    private val lock = Any()

    val myNodeId: String get() = identityStore.nodeId
    var myNodeName: String
        get() = identityStore.nodeName
        set(value) = identityStore.updateProfile(value, identityStore.location)
    var myLocation: String
        get() = identityStore.location
        set(value) = identityStore.updateProfile(identityStore.nodeName, value)
    val myPublicKeyString: String get() = identityStore.publicKeyBase64
    val fingerprint: String get() = identityStore.fingerprint

    private val _realPeers = MutableStateFlow<List<PeerEntity>>(emptyList())
    val realPeers: StateFlow<List<PeerEntity>> = _realPeers.asStateFlow()

    // Direct Bluetooth links and remote nodes learned through signed presence packets.
    private val directPeers = ConcurrentHashMap<String, PeerEntity>()
    private val remotePeers = ConcurrentHashMap<String, PeerEntity>()

    private val _networkingActive = MutableStateFlow(false)
    val networkingActive: StateFlow<Boolean> = _networkingActive.asStateFlow()

    private data class PendingOutgoing(
        val messageId: String,
        val content: String,
        val recipientId: String,
        val isGroup: Boolean,
        val groupId: String?,
        val groupName: String?,
        val timestamp: Long
    )

    private data class RelayEntry(
        val packet: MeshPacket,
        val expiresAt: Long,
        var lastSentAt: Long
    )

    private val pendingOutgoing = ConcurrentHashMap<String, PendingOutgoing>()
    private val pendingPackets = ConcurrentHashMap<String, MeshPacket>()
    private val lastAttemptAt = ConcurrentHashMap<String, Long>()
    private val relayStore = ConcurrentHashMap<String, RelayEntry>()

    private var retryJob: Job? = null
    private var onMessageReceivedListener: ((MessageEntity) -> Unit)? = null
    private var onMessageDeliveredListener: ((String) -> Unit)? = null
    private var onMessageStateChangedListener: ((String, String) -> Unit)? = null

    private val transport: BluetoothMeshTransport by lazy {
        BluetoothMeshTransport(
            context = context,
            scope = scope,
            myNodeIdProvider = { identityStore.nodeId },
            myNodeNameProvider = { identityStore.nodeName },
            myPublicKeyProvider = { identityStore.publicKeyBase64 },
            myLocationProvider = { identityStore.location },
            onPeerConnected = ::handlePeerConnected,
            onPeerDisconnected = ::handlePeerDisconnected,
            onPacketReceived = ::handleIncomingLine,
            onStateChanged = { state -> Log.d(tag, "[BluetoothMesh] Estado: $state") }
        )
    }

    fun setOnMessageReceivedListener(listener: (MessageEntity) -> Unit) {
        onMessageReceivedListener = listener
    }

    fun setOnMessageDeliveredListener(listener: (String) -> Unit) {
        onMessageDeliveredListener = listener
    }

    fun setOnMessageStateChangedListener(listener: (String, String) -> Unit) {
        onMessageStateChangedListener = listener
    }

    fun updateProfile(name: String, newLocation: String) {
        identityStore.updateProfile(name, newLocation)
    }

    /**
     * Starts the Bluetooth transport. Returns false when Bluetooth is off or
     * permission is missing; Activity calls this again when the user enables
     * Bluetooth or grants permission.
     */
    fun startServices(): Boolean {
        if (_networkingActive.value) return true
        val started = try {
            transport.start()
        } catch (e: Exception) {
            Log.e(tag, "Erro ao iniciar o transporte", e)
            false
        }
        _networkingActive.value = started
        if (!started) return false
        loadPendingFromDatabase()
        startTicker()
        return true
    }

    fun stopServices() {
        if (!_networkingActive.value) return
        _networkingActive.value = false
        retryJob?.cancel()
        retryJob = null
        try {
            transport.stop()
        } catch (e: Exception) {
            Log.e(tag, "Erro ao parar o transporte", e)
        }
        relayStore.clear()
    }

    // ---------------------------------------------------------------------
    // Sending side
    // ---------------------------------------------------------------------

    fun enqueueMessage(
        content: String,
        recipientId: String,
        isGroupChat: Boolean = false,
        groupId: String? = null,
        groupName: String? = null
    ): MessageEntity {
        val now = System.currentTimeMillis()
        val messageId = UUID.randomUUID().toString()
        val destination = if (isGroupChat) groupId ?: recipientId else recipientId
        val message = MessageEntity(
            id = messageId,
            senderId = myNodeId,
            senderName = identityStore.nodeName,
            receiverId = destination,
            isGroup = isGroupChat,
            groupId = if (isGroupChat) destination else null,
            content = content,
            messageType = "TEXT",
            timestamp = now,
            status = "PENDING",
            ttl = MeshPacket.DEFAULT_TTL,
            hopCount = 0,
            routePath = myNodeId
        )
        pendingOutgoing[messageId] = PendingOutgoing(
            messageId = messageId,
            content = content,
            recipientId = destination,
            isGroup = isGroupChat,
            groupId = if (isGroupChat) destination else null,
            groupName = groupName,
            timestamp = now
        )
        return message
    }

    fun dispatchMessage(messageId: String) {
        if (_networkingActive.value) startTicker()
        scope.launch(Dispatchers.Default) { attemptSend(messageId, force = true) }
    }

    private fun attemptSend(messageId: String, force: Boolean = false) {
        val pending = pendingOutgoing[messageId] ?: return
        val now = System.currentTimeMillis()
        if (!force && now - (lastAttemptAt[messageId] ?: 0L) < RETRY_INTERVAL_MS) return
        lastAttemptAt[messageId] = now

        if (pending.isGroup) {
            val groupId = pending.groupId ?: pending.recipientId
            val unsigned = MeshPacket(
                type = MeshPacketType.DATA,
                id = messageId,
                sourceId = myNodeId,
                senderName = identityStore.nodeName,
                destinationId = groupId,
                isGroup = true,
                groupId = groupId,
                groupName = pending.groupName,
                payloadType = "TEXT",
                payload = pending.content,
                timestamp = pending.timestamp,
                ttl = MeshPacket.DEFAULT_TTL,
                hopCount = 0,
                routePath = listOf(myNodeId),
                visitedNodes = listOf(myNodeId),
                encryption = MeshPacket.ENCRYPTION_NONE,
                senderPublicKey = myPublicKeyString
            )
            val signed = signPacket(unsigned)
            deduplicator.markSeen(messageId)
            val sent = if (_networkingActive.value) transport.sendToAll(MeshPacketCodec.encode(signed)) else 0
            if (sent > 0) {
                pendingOutgoing.remove(messageId)
                onMessageStateChangedListener?.invoke(messageId, "SENT")
            }
            return
        }

        val recipientPublicKey = peerKeyStore.get(pending.recipientId) ?: return
        val packet = pendingPackets[messageId] ?: run {
            val encrypted = MeshCrypto.encrypt(pending.content, recipientPublicKey)
            val unsigned = MeshPacket(
                type = MeshPacketType.DATA,
                id = messageId,
                sourceId = myNodeId,
                senderName = identityStore.nodeName,
                destinationId = pending.recipientId,
                isGroup = false,
                payloadType = "TEXT",
                payload = encrypted.ciphertextBase64,
                timestamp = pending.timestamp,
                ttl = MeshPacket.DEFAULT_TTL,
                hopCount = 0,
                routePath = listOf(myNodeId),
                visitedNodes = listOf(myNodeId),
                encryption = MeshPacket.ENCRYPTION_ECDH_AESGCM,
                nonce = encrypted.nonceBase64,
                ephemeralPublicKey = encrypted.ephemeralPublicKeyBase64,
                senderPublicKey = myPublicKeyString
            )
            signPacket(unsigned).also { pendingPackets[messageId] = it }
        }
        deduplicator.markSeen(messageId)
        val sent = if (_networkingActive.value) transport.sendToAll(MeshPacketCodec.encode(packet)) else 0
        if (sent > 0) {
            onMessageStateChangedListener?.invoke(messageId, "SENT")
        }
    }

    private fun signPacket(packet: MeshPacket): MeshPacket =
        packet.copy(signature = identityStore.sign(packet.immutableSignableString()))

    // ---------------------------------------------------------------------
    // Receiving / routing side
    // ---------------------------------------------------------------------

    private fun handleIncomingLine(fromPeerId: String, payload: String) {
        val packet = MeshPacketCodec.decode(payload)
        if (packet == null) {
            Log.w(tag, "Pacote inválido recebido de $fromPeerId (${payload.length} chars): ${payload.take(160)}")
            return
        }
        scope.launch(Dispatchers.Default) { processPacket(fromPeerId, packet) }
    }

    private fun processPacket(fromPeerId: String, packet: MeshPacket) {
        if (packet.sourceId == myNodeId) return
        if (packet.senderPublicKey.isBlank() || packet.signature.isBlank()) {
            Log.w(tag, "Pacote sem remetente/assinatura; a descartar")
            return
        }
        if (!MeshCrypto.verify(packet.immutableSignableString(), packet.signature, packet.senderPublicKey)) {
            Log.e(tag, "Assinatura inválida em pacote de ${packet.sourceId}; a descartar")
            return
        }
        val hadKey = peerKeyStore.get(packet.sourceId) != null
        if (!peerKeyStore.register(packet.sourceId, packet.senderPublicKey)) {
            Log.e(tag, "Chave pública de ${packet.sourceId} mudou; a descartar pacote")
            return
        }
        if (!hadKey) {
            // A new identity key may unlock messages that were waiting for it.
            scope.launch(Dispatchers.Default) {
                pendingOutgoing.keys.toList().forEach { id -> attemptSend(id, force = true) }
            }
        }
        if (!deduplicator.markSeen(packet.id)) {
            // If a sender retries because the ACK was lost, answer it again.
            if (packet.type == MeshPacketType.DATA && !packet.isGroup && packet.destinationId == myNodeId) {
                sendAck(packet)
            }
            return
        }
        if (packet.visitedNodes.contains(myNodeId)) {
            Log.d(tag, "Loops evitado: ${myNodeId.take(8)} já consta em visitedNodes")
            return
        }
        if (packet.ttl <= 0) {
            Log.d(tag, "TTL esgotado para ${packet.id.take(8)}; a descartar")
            return
        }

        val isForMe = !packet.isGroup && packet.destinationId == myNodeId
        when (packet.type) {
            MeshPacketType.PRESENCE -> {
                // Presence packets distribute public keys across the mesh so
                // multi-hop senders can encrypt to nodes they are not linked to.
                handlePresence(packet)
                forwardPacket(packet, fromPeerId)
            }
            MeshPacketType.ACK -> {
                if (isForMe) {
                    handleAck(packet)
                } else {
                    forwardPacket(packet, fromPeerId)
                }
            }
            MeshPacketType.DATA -> {
                when {
                    isForMe -> {
                        if (handleDirectData(packet)) {
                            sendAck(packet)
                        }
                    }
                    packet.isGroup -> {
                        handleGroupData(packet)
                        forwardPacket(packet, fromPeerId)
                    }
                    else -> forwardPacket(packet, fromPeerId)
                }
            }
        }
    }

    private fun handleDirectData(packet: MeshPacket): Boolean {
        if (packet.encryption != MeshPacket.ENCRYPTION_ECDH_AESGCM) {
            Log.w(tag, "Mensagem direta sem cifra v1; a descartar")
            return false
        }
        val plaintext = try {
            identityStore.decrypt(
                MeshCrypto.EncryptedPayload(
                    ciphertextBase64 = packet.payload,
                    nonceBase64 = packet.nonce,
                    ephemeralPublicKeyBase64 = packet.ephemeralPublicKey
                )
            )
        } catch (e: Exception) {
            Log.e(tag, "Falha ao decifrar mensagem direta de ${packet.sourceId}", e)
            return false
        }
        val message = MessageEntity(
            id = packet.id,
            senderId = packet.sourceId,
            senderName = packet.senderName,
            receiverId = myNodeId,
            isGroup = false,
            groupId = null,
            content = plaintext,
            messageType = packet.payloadType,
            timestamp = packet.timestamp,
            status = "DELIVERED",
            ttl = packet.ttl,
            hopCount = packet.hopCount,
            routePath = (packet.routePath + myNodeId).joinToString(",")
        )
        onMessageReceivedListener?.invoke(message)
        return true
    }

    private fun handleGroupData(packet: MeshPacket) {
        val groupId = packet.groupId ?: packet.destinationId
        val groupName = packet.groupName?.takeIf { it.isNotBlank() } ?: "Canal ${groupId.take(8)}"
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (database.groupDao().getGroupById(groupId) == null) {
                    database.groupDao().insertGroup(
                        GroupEntity(
                            id = groupId,
                            name = groupName,
                            creatorId = packet.sourceId,
                            membersCount = 1
                        )
                    )
                }
            }.onFailure { Log.w(tag, "Erro ao registar grupo recebido", it) }
        }
        val message = MessageEntity(
            id = packet.id,
            senderId = packet.sourceId,
            senderName = packet.senderName,
            receiverId = groupId,
            isGroup = true,
            groupId = groupId,
            content = packet.payload,
            messageType = packet.payloadType,
            timestamp = packet.timestamp,
            status = "DELIVERED",
            ttl = packet.ttl,
            hopCount = packet.hopCount,
            routePath = (packet.routePath + myNodeId).joinToString(",")
        )
        onMessageReceivedListener?.invoke(message)
    }

    private fun handleAck(packet: MeshPacket) {
        val ackFor = packet.ackForId
        if (ackFor.isBlank()) return
        pendingOutgoing.remove(ackFor)
        pendingPackets.remove(ackFor)
        relayStore.remove(ackFor)
        onMessageDeliveredListener?.invoke(ackFor)
    }

    private fun sendAck(original: MeshPacket) {
        val ackId = UUID.randomUUID().toString()
        val unsigned = MeshPacket(
            type = MeshPacketType.ACK,
            id = ackId,
            sourceId = myNodeId,
            senderName = identityStore.nodeName,
            destinationId = original.sourceId,
            isGroup = false,
            payload = "",
            timestamp = System.currentTimeMillis(),
            ttl = MeshPacket.DEFAULT_TTL,
            hopCount = 0,
            routePath = listOf(myNodeId),
            visitedNodes = listOf(myNodeId),
            ackForId = original.id,
            encryption = MeshPacket.ENCRYPTION_NONE,
            senderPublicKey = myPublicKeyString
        )
        val signed = signPacket(unsigned)
        deduplicator.markSeen(ackId)
        transport.sendToAll(MeshPacketCodec.encode(signed))
    }

    private fun forwardPacket(packet: MeshPacket, fromPeerId: String) {
        if (packet.ttl <= 1) return
        val forwarded = packet.bumpForForward(myNodeId)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            relayStore[packet.id] = RelayEntry(
                packet = forwarded,
                expiresAt = now + RELAY_TTL_MS,
                lastSentAt = now
            )
        }
        val sent = transport.sendToAll(
            MeshPacketCodec.encode(forwarded),
            excludePeerIds = setOf(fromPeerId)
        )
        Log.d(tag, "Pacote ${packet.id.take(8)} reencaminhado para $sent vizinho(s)")
    }

    // ---------------------------------------------------------------------
    // Peer lifecycle
    // ---------------------------------------------------------------------

    private fun handlePeerConnected(peer: TransportPeer) {
        if (!peerKeyStore.register(peer.nodeId, peer.publicKey)) {
            Log.e(tag, "Chave pública de ${peer.nodeId} mudou; a rejeitar ligação")
            transport.disconnect(peer.nodeId)
            return
        }
        val entity = PeerEntity(
            id = peer.nodeId,
            name = peer.name,
            deviceModel = peer.deviceModel,
            location = peer.location,
            lastSeen = System.currentTimeMillis(),
            isDirectNeighbor = true,
            connectionType = "BLUETOOTH"
        )
        directPeers[peer.nodeId] = entity
        remotePeers.remove(peer.nodeId)
        refreshPeers()
        scope.launch(Dispatchers.IO) {
            runCatching { database.peerDao().insertPeer(entity) }
            pendingOutgoing.keys.toList().forEach { id ->
                attemptSend(id, force = true)
            }
        }
        broadcastPresence()
        Log.d(tag, "Peer ligado: ${peer.name} (${peer.nodeId.take(8)})")
    }

    private fun handlePeerDisconnected(nodeId: String) {
        directPeers.remove(nodeId)
        refreshPeers()
        scope.launch(Dispatchers.IO) {
            runCatching {
                database.peerDao().updateNeighborStatus(nodeId, false, System.currentTimeMillis(), null, null)
            }
        }
        Log.d(tag, "Peer desligado: ${nodeId.take(8)}")
    }

    // ---------------------------------------------------------------------
    // Retry / relay ticker and persistence
    // ---------------------------------------------------------------------

    private fun startTicker() {
        retryJob?.cancel()
        retryJob = scope.launch(Dispatchers.Default) {
            while (isActive && _networkingActive.value) {
                delay(TICK_MS)
                if (!_networkingActive.value) break
                val now = System.currentTimeMillis()

                pendingOutgoing.keys.toList().forEach { id ->
                    attemptSend(id, force = false)
                }

                relayStore.entries.toList().forEach { (id, entry) ->
                    if (now >= entry.expiresAt) {
                        relayStore.remove(id)
                    } else if (now - entry.lastSentAt >= RELAY_RESEND_MS) {
                        val sent = if (_networkingActive.value) {
                            transport.sendToAll(MeshPacketCodec.encode(entry.packet))
                        } else {
                            0
                        }
                        if (sent > 0) entry.lastSentAt = now
                    }
                }
                deduplicator.prune(now)

                var remoteChanged = false
                val remoteIterator = remotePeers.entries.iterator()
                while (remoteIterator.hasNext()) {
                    val entry = remoteIterator.next()
                    if (now - entry.value.lastSeen > REMOTE_PEER_TTL_MS) {
                        remoteIterator.remove()
                        remoteChanged = true
                    }
                }
                if (remoteChanged) refreshPeers()

                if (now - lastPresenceAt >= PRESENCE_INTERVAL_MS) {
                    broadcastPresence()
                }
            }
        }
    }

    private var lastPresenceAt = 0L

    private fun broadcastPresence() {
        if (!_networkingActive.value) return
        lastPresenceAt = System.currentTimeMillis()
        val presencePayload = org.json.JSONObject().apply {
            put("deviceModel", android.os.Build.MODEL)
            put("location", identityStore.location)
        }.toString()
        val unsigned = MeshPacket(
            type = MeshPacketType.PRESENCE,
            sourceId = myNodeId,
            senderName = identityStore.nodeName,
            destinationId = "*",
            payloadType = "PRESENCE",
            payload = presencePayload,
            timestamp = System.currentTimeMillis(),
            ttl = MeshPacket.DEFAULT_TTL,
            hopCount = 0,
            routePath = listOf(myNodeId),
            visitedNodes = listOf(myNodeId),
            encryption = MeshPacket.ENCRYPTION_NONE,
            senderPublicKey = myPublicKeyString
        )
        val signed = signPacket(unsigned)
        deduplicator.markSeen(signed.id)
        transport.sendToAll(MeshPacketCodec.encode(signed))
    }

    private fun handlePresence(packet: MeshPacket) {
        val sourceId = packet.sourceId
        if (directPeers.containsKey(sourceId)) return
        // Direct peers are discovered through the handshake. A presence packet
        // that reached us through at least one relay tells us about a remote node.
        if (packet.hopCount < 1) return
        val distance = packet.hopCount + 1
        val payload = runCatching { org.json.JSONObject(packet.payload) }.getOrNull()
        val model = payload?.optString("deviceModel")?.takeIf { it.isNotBlank() } ?: "Nó mesh remoto"
        val location = payload?.optString("location")?.takeIf { it.isNotBlank() } ?: "Rede mesh local"
        val peer = PeerEntity(
            id = sourceId,
            name = packet.senderName.ifBlank { "Nó ${sourceId.take(6)}" },
            deviceModel = model,
            location = "A $distance saltos • $location",
            lastSeen = System.currentTimeMillis(),
            isDirectNeighbor = false,
            connectionType = "BLUETOOTH_MESH"
        )
        remotePeers[sourceId] = peer
        refreshPeers()
    }

    private fun refreshPeers() {
        val direct = directPeers.values.sortedBy { it.name.lowercase() }
        val remote = remotePeers.values
            .filter { !directPeers.containsKey(it.id) }
            .sortedBy { it.name.lowercase() }
        _realPeers.value = direct + remote
    }

    private fun loadPendingFromDatabase() {
        scope.launch(Dispatchers.IO) {
            val messages = runCatching {
                database.messageDao().getPendingOfflineMessages()
            }.getOrElse {
                Log.w(tag, "Erro ao carregar mensagens pendentes", it)
                emptyList()
            }
            messages.filter { it.senderId == myNodeId && !it.isGroup }.forEach { entity ->
                pendingOutgoing.putIfAbsent(
                    entity.id,
                    PendingOutgoing(
                        messageId = entity.id,
                        content = entity.content,
                        recipientId = entity.receiverId,
                        isGroup = false,
                        groupId = null,
                        groupName = null,
                        timestamp = entity.timestamp
                    )
                )
            }
        }
    }

    companion object {
        private const val TICK_MS = 8_000L
        private const val RETRY_INTERVAL_MS = 10_000L
        private const val RELAY_RESEND_MS = 10_000L
        private const val RELAY_TTL_MS = 5 * 60 * 1000L
        private const val PRESENCE_INTERVAL_MS = 30_000L
        private const val REMOTE_PEER_TTL_MS = 120_000L
    }
}
