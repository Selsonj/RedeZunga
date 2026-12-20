package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ZungaApplication
import com.example.data.ZungaRepository
import com.example.data.database.GroupEntity
import com.example.data.database.MessageEntity
import com.example.data.database.PeerEntity
import com.example.network.ZungaMeshEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed class ZungaScreen {
    object Splash : ZungaScreen()
    object Onboarding : ZungaScreen()
    object Dashboard : ZungaScreen()
    data class ChatRoom(val id: String, val name: String, val isGroup: Boolean) : ZungaScreen()
}

class ZungaViewModel(application: Application) : AndroidViewModel(application) {

    private val runtime = (application as ZungaApplication).runtime

    private val _currentScreen = MutableStateFlow<ZungaScreen>(ZungaScreen.Splash)
    val currentScreen = _currentScreen.asStateFlow()

    private val _myNodeName = MutableStateFlow("Zunga Node")
    val myNodeName = _myNodeName.asStateFlow()

    private val _myLocation = MutableStateFlow("Moçâmedes, Namibe")
    val myLocation = _myLocation.asStateFlow()

    private val _activeChatPeerId = MutableStateFlow<String?>(null)
    private val _activeChatIsGroup = MutableStateFlow(false)

    private var repository: ZungaRepository? = null
    var meshEngine: ZungaMeshEngine? = null
        private set
    var initializationError: String? = null
        private set
    var identityFingerprint: String = ""
        private set

    val myNodeId: String get() = meshEngine?.myNodeId ?: ""
    val publicKeyStr: String get() = meshEngine?.myPublicKeyString ?: ""

    init {
        try {
            meshEngine = runtime.engine
            repository = runtime.repository
            identityFingerprint = runtime.identityStore.fingerprint
            _myNodeName.value = runtime.identityStore.nodeName
            _myLocation.value = runtime.identityStore.location
            _currentScreen.value = if (runtime.identityStore.onboardingCompleted) {
                ZungaScreen.Dashboard
            } else {
                ZungaScreen.Splash
            }
        } catch (e: Throwable) {
            android.util.Log.e("ZungaViewModel", "FATAL EXCEPTION DURING VIEWMODEL INSTANTIATION", e)
            initializationError = "Error: ${e.javaClass.simpleName}: ${e.message}\n" +
                e.stackTrace.take(15).joinToString("\n") { "  at ${it.className}.${it.methodName}(${it.fileName}:${it.lineNumber})" }
        }
    }

    val isMeshEngineRunning: StateFlow<Boolean> =
        meshEngine?.networkingActive ?: MutableStateFlow(false).asStateFlow()

    val activePeers: StateFlow<List<PeerEntity>> =
        (repository?.activePeersFlow ?: emptyFlow())
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val conversations: StateFlow<List<MessageEntity>> =
        (repository?.conversationsFlow ?: emptyFlow())
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val groups: StateFlow<List<GroupEntity>> =
        (repository?.groupsFlow ?: emptyFlow())
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    val activeChatMessages: StateFlow<List<MessageEntity>> =
        combine(_activeChatPeerId, _activeChatIsGroup) { id, isGroup -> id to isGroup }
            .flatMapLatest { (id, isGroup) ->
                val repo = repository
                if (id == null || repo == null) {
                    flowOf(emptyList())
                } else if (isGroup) {
                    repo.getGroupMessagesFlow(id)
                } else {
                    repo.getChatMessagesFlow(id)
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun navigateTo(screen: ZungaScreen) {
        _currentScreen.value = screen
        if (screen is ZungaScreen.ChatRoom) {
            _activeChatPeerId.value = screen.id
            _activeChatIsGroup.value = screen.isGroup
        } else {
            _activeChatPeerId.value = null
            _activeChatIsGroup.value = false
        }
    }

    fun updateProfile(name: String, location: String) {
        _myNodeName.value = name.trim()
        _myLocation.value = location.trim()
        meshEngine?.updateProfile(name.trim(), location.trim())
    }

    fun completeOnboarding() {
        runtime.identityStore.markOnboardingCompleted()
        navigateTo(ZungaScreen.Dashboard)
    }

    fun sendTextMessage(content: String) {
        val peerId = _activeChatPeerId.value ?: return
        val isGroup = _activeChatIsGroup.value
        val repo = repository ?: return
        viewModelScope.launch {
            if (isGroup) {
                repo.sendChatMessage(content, peerId, isGroup = true, groupId = peerId)
            } else {
                repo.sendChatMessage(content, peerId, isGroup = false)
            }
        }
    }

    fun createGroupChannel(name: String) {
        val repo = repository ?: return
        viewModelScope.launch { repo.createGroup(name) }
    }

    fun toggleMeshNetwork(enabled: Boolean) {
        val engine = meshEngine ?: return
        if (enabled) engine.startServices() else engine.stopServices()
    }
}
