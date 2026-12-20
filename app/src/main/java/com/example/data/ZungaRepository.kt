package com.example.data

import android.content.Context
import com.example.data.database.GroupEntity
import com.example.data.database.MessageEntity
import com.example.data.database.PeerEntity
import com.example.data.database.RouteHopEntity
import com.example.data.database.ZungaDatabase
import com.example.network.ZungaMeshEngine
import com.example.notifications.MessageNotifier
import com.example.runtime.AppState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.util.UUID

class ZungaRepository(
    private val context: Context,
    private val database: ZungaDatabase,
    val meshEngine: ZungaMeshEngine,
    private val scope: CoroutineScope
) {
    private val peerDao = database.peerDao()
    private val messageDao = database.messageDao()
    private val groupDao = database.groupDao()
    private val routeHopDao = database.routeHopDao()

    // Only peers with a live Bluetooth link are shown as active neighbours.
    val activePeersFlow: StateFlow<List<PeerEntity>> = meshEngine.realPeers

    val conversationsFlow: Flow<List<MessageEntity>> =
        messageDao.getChatConversations(meshEngine.myNodeId)

    val groupsFlow: Flow<List<GroupEntity>> = groupDao.getAllGroups()

    private val _incomingMessages = MutableSharedFlow<MessageEntity>(extraBufferCapacity = 32)
    val incomingMessages: SharedFlow<MessageEntity> = _incomingMessages.asSharedFlow()

    init {
        meshEngine.setOnMessageReceivedListener { messageEntity ->
            scope.launch {
                insertMessage(messageEntity)
                _incomingMessages.emit(messageEntity)

                if (!AppState.isForeground) {
                    val chatId = if (messageEntity.isGroup) {
                        messageEntity.groupId ?: messageEntity.receiverId
                    } else {
                        messageEntity.senderId
                    }
                    val chatName = if (messageEntity.isGroup) {
                        runCatching { groupDao.getGroupById(chatId)?.name }.getOrNull() ?: "Canal público"
                    } else {
                        messageEntity.senderName
                    }
                    MessageNotifier.notifyIncoming(
                        context = context,
                        message = messageEntity,
                        chatId = chatId,
                        chatName = chatName,
                        isGroup = messageEntity.isGroup
                    )
                }

                val existing = peerDao.getPeerById(messageEntity.senderId)
                if (existing == null) {
                    peerDao.insertPeer(
                        PeerEntity(
                            id = messageEntity.senderId,
                            name = messageEntity.senderName,
                            deviceModel = "Dispositivo remoto",
                            location = "Rede mesh local",
                            isDirectNeighbor = false
                        )
                    )
                }

                if (messageEntity.routePath.isNotEmpty()) {
                    val hops = messageEntity.routePath.split(",").filter { it.isNotBlank() }
                    for (index in 0 until hops.size - 1) {
                        routeHopDao.insertHop(
                            RouteHopEntity(
                                messageId = messageEntity.id,
                                fromNode = hops[index],
                                toNode = hops[index + 1]
                            )
                        )
                    }
                }
            }
        }

        meshEngine.setOnMessageDeliveredListener { messageId ->
            scope.launch { messageDao.updateMessageStatus(messageId, "DELIVERED") }
        }

        meshEngine.setOnMessageStateChangedListener { messageId, status ->
            scope.launch { messageDao.updateMessageStatus(messageId, status) }
        }
    }

    fun getChatMessagesFlow(peerId: String): Flow<List<MessageEntity>> =
        messageDao.getPrivateChatMessages(peerId, meshEngine.myNodeId)

    fun getGroupMessagesFlow(groupId: String): Flow<List<MessageEntity>> =
        messageDao.getGroupChatMessages(groupId)

    suspend fun insertMessage(message: MessageEntity) {
        messageDao.insertMessage(message)
    }

    suspend fun sendChatMessage(
        content: String,
        recipientId: String,
        isGroup: Boolean = false,
        groupId: String? = null
    ) {
        val resolvedGroupId = if (isGroup) (groupId ?: recipientId) else null
        val groupName = resolvedGroupId?.let { groupDao.getGroupById(it)?.name }
        val message = meshEngine.enqueueMessage(
            content = content,
            recipientId = recipientId,
            isGroupChat = isGroup,
            groupId = resolvedGroupId,
            groupName = groupName
        )
        messageDao.insertMessage(message)

        if (!isGroup) {
            if (peerDao.getPeerById(recipientId) == null) {
                val realPeer = meshEngine.realPeers.value.find { it.id == recipientId }
                peerDao.insertPeer(
                    PeerEntity(
                        id = recipientId,
                        name = realPeer?.name ?: "Zunga Peer",
                        deviceModel = realPeer?.deviceModel ?: "Ativo",
                        location = realPeer?.location ?: "Próximo",
                        isDirectNeighbor = realPeer?.isDirectNeighbor == true
                    )
                )
            }
        }
        meshEngine.dispatchMessage(message.id)
    }

    suspend fun createGroup(name: String) {
        val newGroupId = "group-${UUID.randomUUID().toString().take(8)}"
        groupDao.insertGroup(
            GroupEntity(
                id = newGroupId,
                name = name,
                creatorId = meshEngine.myNodeId,
                membersCount = 1
            )
        )

        val welcomeMsg = MessageEntity(
            id = UUID.randomUUID().toString(),
            senderId = "sistema-zunga",
            senderName = "Rede Zunga",
            receiverId = newGroupId,
            isGroup = true,
            groupId = newGroupId,
            content = "Criaste o canal de conversação: $name. As mensagens deste canal são públicas na rede mesh local.",
            timestamp = System.currentTimeMillis(),
            status = "DELIVERED"
        )
        messageDao.insertMessage(welcomeMsg)
    }
}
