package com.example

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.database.GroupEntity
import com.example.data.database.MessageEntity
import com.example.data.database.PeerEntity
import com.example.notifications.MessageNotifier
import com.example.runtime.AppState
import com.example.ui.ZungaScreen
import com.example.ui.ZungaViewModel
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Professional Polish Light Theme matching enterprise guidelines
val SlateBackground = Color(0xFFFDFBFF)
val SlateCard = Color(0xFFFFFFFF)
val SlateCardSecondary = Color(0xFFF3F4F9)
val GoldAccent = Color(0xFF005AC1) // Indigo/Blue Primary
val CrimsonAccent = Color(0xFFBA1A1A) // Red Accent/Danger
val EmeraldConnected = Color(0xFF00875A) // Connected green
val TextLight = Color(0xFF1C1B1F) // Primary Text (Dark)
val TextMuted = Color(0xFF5D5E67) // Secondary Muted Text

class MainActivity : ComponentActivity() {
    private val viewModel: ZungaViewModel by viewModels()

    private val requestBluetoothEnableLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            Toast.makeText(this, "Bluetooth ativado. A iniciar rede mesh...", Toast.LENGTH_SHORT).show()
            ensureMeshRunning()
        } else {
            Toast.makeText(this, "O Bluetooth é necessário para a rede mesh offline.", Toast.LENGTH_LONG).show()
        }
    }

    private fun hasRequiredBluetoothPermissions(): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(android.Manifest.permission.BLUETOOTH_ADVERTISE) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requiredBluetoothPermissions(): Array<String> {
        val permissions = mutableListOf<String>()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            permissions.add(android.Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(android.Manifest.permission.BLUETOOTH_ADVERTISE)
            permissions.add(android.Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            permissions.add(android.Manifest.permission.ACCESS_FINE_LOCATION)
            permissions.add(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        return permissions.filter {
            checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
    }

    private fun notificationPermissionMissing(): Boolean =
        android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun notificationAlreadyAsked(): Boolean =
        getSharedPreferences("zunga_ui", MODE_PRIVATE).getBoolean("notif_asked", false)

    private fun markNotificationAsked() {
        getSharedPreferences("zunga_ui", MODE_PRIVATE).edit().putBoolean("notif_asked", true).apply()
    }

    private fun requiredPermissions(): Array<String> {
        val permissions = requiredBluetoothPermissions().toMutableList()
        if (notificationPermissionMissing() && !notificationAlreadyAsked()) {
            permissions.add(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        return permissions.toTypedArray()
    }

    private fun bluetoothEnabled(): Boolean {
        val bluetoothManager = getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        val adapter = bluetoothManager?.adapter ?: return false
        return try {
            adapter.isEnabled
        } catch (e: SecurityException) {
            false
        }
    }

    private fun requestBluetoothEnable() {
        try {
            requestBluetoothEnableLauncher.launch(
                android.content.Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)
            )
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "Não foi possível abrir o diálogo de Bluetooth", e)
            Toast.makeText(this, "Ativa o Bluetooth nas definições do aparelho.", Toast.LENGTH_LONG).show()
        }
    }

    private fun ensureMeshRunning() {
        if (!hasRequiredBluetoothPermissions()) {
            val missing = requiredBluetoothPermissions()
            if (missing.isNotEmpty()) requestPermissionLauncher.launch(missing)
            return
        }
        if (!bluetoothEnabled()) {
            requestBluetoothEnable()
            return
        }
        val runtime = (application as com.example.ZungaApplication).runtime
        if (runtime.startMesh()) {
            com.example.service.MeshForegroundService.start(this)
        }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasRequiredBluetoothPermissions()) {
            ensureMeshRunning()
        } else {
            Toast.makeText(this, "As permissões de Bluetooth são necessárias para a comunicação offline.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        AppState.isForeground = true
        if (hasRequiredBluetoothPermissions() && bluetoothEnabled()) {
            ensureMeshRunning()
        }
    }

    override fun onPause() {
        AppState.isForeground = false
        super.onPause()
    }

    private fun handleNotificationIntent(intent: android.content.Intent?) {
        val chatId = intent?.getStringExtra(MessageNotifier.EXTRA_CHAT_ID) ?: return
        val chatName = intent.getStringExtra(MessageNotifier.EXTRA_CHAT_NAME) ?: "Conversa"
        val isGroup = intent.getBooleanExtra(MessageNotifier.EXTRA_IS_GROUP, false)
        viewModel.navigateTo(ZungaScreen.ChatRoom(chatId, chatName, isGroup))
        intent.removeExtra(MessageNotifier.EXTRA_CHAT_ID)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleNotificationIntent(intent)

        val missing = requiredPermissions()
        val bluetoothMissing = requiredBluetoothPermissions()
        if (bluetoothMissing.isNotEmpty()) {
            if (notificationPermissionMissing()) markNotificationAsked()
            requestPermissionLauncher.launch(missing)
        } else if (notificationPermissionMissing() && !notificationAlreadyAsked()) {
            markNotificationAsked()
            requestPermissionLauncher.launch(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS))
        } else if (bluetoothEnabled()) {
            ensureMeshRunning()
        } else {
            requestBluetoothEnable()
        }

        enableEdgeToEdge()
        setContent {
            MyApplicationTheme(darkTheme = false) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = SlateBackground
                ) {
                    val initErr = viewModel.initializationError
                    if (initErr != null) {
                        InitializationErrorScreen(initErr)
                    } else {
                        val currentScreen by viewModel.currentScreen.collectAsStateWithLifecycle()
                        
                        // Manage android native back presses on sub-screens gracefully
                        BackHandler(enabled = currentScreen != ZungaScreen.Splash && currentScreen != ZungaScreen.Dashboard) {
                            viewModel.navigateTo(ZungaScreen.Dashboard)
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .windowInsetsPadding(WindowInsets.statusBars)
                                .windowInsetsPadding(WindowInsets.navigationBars)
                        ) {
                            Crossfade(
                                targetState = currentScreen,
                                animationSpec = tween(durationMillis = 350)
                            ) { screen ->
                                when (screen) {
                                    is ZungaScreen.Splash -> SplashScreen(viewModel)
                                    is ZungaScreen.Onboarding -> OnboardingScreen(viewModel)
                                    is ZungaScreen.Dashboard -> DashboardScreen(viewModel)
                                    is ZungaScreen.ChatRoom -> ChatRoomScreen(viewModel, screen.id, screen.name, screen.isGroup)
                                }
                            }
                            InAppNotificationHost(viewModel)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun InitializationErrorScreen(errorText: String) {
    val context = LocalContext.current
    var isWiping by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0E1116))
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Spacer(modifier = Modifier.height(32.dp))
        
        Text(
            text = "REDE ZUNGA DIAGNOSTIC CONSOLE",
            color = Color(0xFFFFB300),
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp,
            fontFamily = FontFamily.Monospace,
            textAlign = TextAlign.Center
        )
        
        Spacer(modifier = Modifier.height(16.dp))
        
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFFBA1A1A).copy(alpha = 0.15f)),
            border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFBA1A1A)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "CRITICAL ENGINE SYSTEM INOPERABLE \nOffline mesh components could not start because of a database mismatch or hardware signature issue.",
                color = Color(0xFFFFDAD6),
                fontSize = 13.sp,
                fontFamily = FontFamily.SansSerif,
                modifier = Modifier.padding(16.dp),
                textAlign = TextAlign.Center
            )
        }
        
        Spacer(modifier = Modifier.height(16.dp))
        
        Text(
            text = "Stacktrace & Log Diagnostics:",
            color = Color(0xFF90A4AE),
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.align(Alignment.Start)
        )
        
        Spacer(modifier = Modifier.height(6.dp))
        
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFF181C24), shape = RoundedCornerShape(8.dp))
                .border(2.dp, Color(0xFF222834), shape = RoundedCornerShape(8.dp))
                .padding(12.dp)
        ) {
            val scrollState = rememberScrollState()
            Text(
                text = errorText,
                color = Color(0xFFECEFF1).copy(alpha = 0.9f),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
            )
        }
        
        Spacer(modifier = Modifier.height(20.dp))
        
        Button(
            onClick = {
                isWiping = true
                try {
                    context.deleteDatabase("zunga_mesh_database")
                    Toast.makeText(context, "Storage wiped. Restarting app...", Toast.LENGTH_LONG).show()
                    android.os.Process.killProcess(android.os.Process.myPid())
                    System.exit(0)
                } catch (e: Exception) {
                    Toast.makeText(context, "Wipe failed: ${e.message}", Toast.LENGTH_LONG).show()
                } finally {
                    isWiping = false
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFBA1A1A)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = if (isWiping) "WIPING..." else "WIPE LOCAL ENGINE STORAGE & RESTART",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp
            )
        }
        
        Spacer(modifier = Modifier.height(12.dp))
        
        Text(
            text = "Isto apaga a base de dados SQLite local. A identidade do nó é guardada separadamente e mantém-se.",
            color = Color(0xFF5D5E67),
            fontSize = 10.sp,
            textAlign = TextAlign.Center,
            fontFamily = FontFamily.SansSerif
        )
        
        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
fun SplashScreen(viewModel: ZungaViewModel) {
    val infiniteTransition = rememberInfiniteTransition()
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 0.95f,
        targetValue = 1.05f,
        animationSpec = infiniteRepeatable(
            animation = tween(1500, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        )
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(SlateBackground, Color(0xFFEDEEF6))
                )
            )
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        // App mascot logo / icon visual representations
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(140.dp)
                .background(SlateCard, CircleShape)
                .border(2.dp, GoldAccent, CircleShape)
                .padding(16.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Share,
                contentDescription = "Zunga Logo",
                tint = GoldAccent,
                modifier = Modifier
                    .size(68.dp)
            )
            
            // Pulse rings surrounding the hub
            Box(
                modifier = Modifier
                    .size(130.dp)
                    .border(
                        width = 1.dp,
                        color = GoldAccent.copy(alpha = 0.25f),
                        shape = CircleShape
                    )
            )
        }

        Spacer(modifier = Modifier.height(32.dp))

        Text(
            text = "REDE ZUNGA",
            fontSize = 32.sp,
            fontWeight = FontWeight.Bold,
            color = GoldAccent,
            fontFamily = FontFamily.SansSerif,
            letterSpacing = 4.sp
        )

        Text(
            text = "Comunicação Descentralizada Offline-First",
            fontSize = 14.sp,
            color = TextMuted,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp)
        )

        Spacer(modifier = Modifier.height(16.dp))

        // Grid pattern highlight representing peer map
        Box(
            modifier = Modifier
                .fillMaxWidth(0.8f)
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(GoldAccent.copy(alpha = 0.2f))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.4f)
                    .fillMaxHeight()
                    .background(CrimsonAccent)
                    .align(Alignment.Center)
            )
        }

        Spacer(modifier = Modifier.height(64.dp))

        ElevatedButton(
            onClick = { viewModel.navigateTo(ZungaScreen.Onboarding) },
            colors = ButtonDefaults.elevatedButtonColors(
                containerColor = GoldAccent,
                contentColor = SlateBackground
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
        ) {
            Text(
                text = "COMEÇAR AGORA",
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                letterSpacing = 1.sp
            )
        }
        
        Spacer(modifier = Modifier.height(16.dp))
        
        Text(
            text = "Inspirado pela força dos zungueiros de Angola. P2P Mesh.",
            fontSize = 12.sp,
            color = TextMuted.copy(alpha = 0.7f),
            textAlign = TextAlign.Center
        )
    }
}

@Composable
fun OnboardingScreen(viewModel: ZungaViewModel) {
    var step by remember { mutableStateOf(1) }
    var inputName by remember { mutableStateOf(viewModel.myNodeName.value) }
    var selectedLocation by remember { mutableStateOf("Moçâmedes Centro, Namibe") }
    
    val locations = listOf(
        "Moçâmedes Centro, Namibe",
        "Praia Amélia, Moçâmedes",
        "Bairro Facim, Moçâmedes",
        "Torre do Tombo, Moçâmedes",
        "Saco Mar, Moçâmedes",
        "Aeroporto, Moçâmedes",
        "Bibala, Namibe",
        "Camucuio, Namibe",
        "Tômbua, Namibe"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SlateBackground)
            .padding(24.dp)
    ) {
        IconButton(
            onClick = {
                if (step > 1) step-- else viewModel.navigateTo(ZungaScreen.Splash)
            },
            modifier = Modifier.padding(top = 8.dp)
        ) {
            Icon(Icons.Filled.ArrowBack, contentDescription = "Voltar", tint = TextLight)
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (step == 1) {
            Text(
                text = "Como queres ser identificado?",
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                color = TextLight
            )
            
            Text(
                text = "Este apelido será visto pelos dispositivos vizinhos na rede mesh.",
                fontSize = 14.sp,
                color = TextMuted,
                modifier = Modifier.padding(top = 8.dp, bottom = 24.dp)
            )

            OutlinedTextField(
                value = inputName,
                onValueChange = { inputName = it },
                label = { Text("Nome do seu nó", color = GoldAccent) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = GoldAccent,
                    unfocusedBorderColor = TextMuted,
                    focusedTextColor = TextLight,
                    unfocusedTextColor = TextLight
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Spacer(modifier = Modifier.weight(1f))

            Button(
                onClick = { step = 2 },
                enabled = inputName.trim().isNotEmpty(),
                colors = ButtonDefaults.buttonColors(containerColor = GoldAccent, contentColor = SlateBackground),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
            ) {
                Text("PROSSEGUIR", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            }
        } else if (step == 2) {
            Text(
                text = "Selecione a sua Região",
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                color = TextLight
            )
            
            Text(
                text = "Ajuda os repetidores locais a traçar rotas eficientes para as mensagens.",
                fontSize = 14.sp,
                color = TextMuted,
                modifier = Modifier.padding(top = 8.dp, bottom = 24.dp)
            )

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                items(locations) { loc ->
                    val isSelected = loc == selectedLocation
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isSelected) SlateCardSecondary else SlateCard)
                            .border(
                                width = if (isSelected) 1.5.dp else 0.dp,
                                color = if (isSelected) GoldAccent else Color.Transparent,
                                shape = RoundedCornerShape(12.dp)
                            )
                            .clickable { selectedLocation = loc }
                            .padding(16.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.LocationOn,
                                contentDescription = "Região",
                                tint = if (isSelected) GoldAccent else TextMuted
                            )
                            Spacer(modifier = Modifier.width(16.dp))
                            Text(
                                text = loc,
                                color = if (isSelected) GoldAccent else TextLight,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                fontSize = 16.sp
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Button(
                onClick = {
                    viewModel.updateProfile(inputName, selectedLocation)
                    step = 3
                },
                colors = ButtonDefaults.buttonColors(containerColor = GoldAccent, contentColor = SlateBackground),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
            ) {
                Text("CONTINUAR", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            }
        } else {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = "Sucesso",
                    tint = EmeraldConnected,
                    modifier = Modifier.size(96.dp)
                )
                Spacer(modifier = Modifier.height(24.dp))
                Text(
                    text = "Identidade Local Pronta",
                    color = TextLight,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "O teu ID de nó e as chaves de cifra ficam guardados apenas neste aparelho e são reutilizados nos próximos arranques.",
                    color = TextMuted,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
                Text(
                    text = "ID do nó:\n${viewModel.myNodeId}",
                    color = TextLight,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .background(SlateCard, RoundedCornerShape(8.dp))
                        .padding(12.dp)
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Fingerprint da chave pública:\n${viewModel.identityFingerprint}",
                    color = TextMuted,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 12.dp)
                )

                Spacer(modifier = Modifier.height(32.dp))

                Button(
                    onClick = { viewModel.completeOnboarding() },
                    colors = ButtonDefaults.buttonColors(containerColor = GoldAccent, contentColor = SlateBackground),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth(0.8f)
                        .height(54.dp)
                ) {
                    Text("ENTRAR NA REDE", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                }
            }
        }
    }
}

@Composable
fun DashboardScreen(viewModel: ZungaViewModel) {
    var selectedTab by remember { mutableIntStateOf(0) }
    
    val myName by viewModel.myNodeName.collectAsStateWithLifecycle()
    val myLoc by viewModel.myLocation.collectAsStateWithLifecycle()
    val listPeers by viewModel.activePeers.collectAsStateWithLifecycle()
    val listGroups by viewModel.groups.collectAsStateWithLifecycle()
    val listChats by viewModel.conversations.collectAsStateWithLifecycle()
    val unreadCounts by viewModel.unreadCounts.collectAsStateWithLifecycle()
    val totalUnread = unreadCounts.values.sum()

    Scaffold(
        bottomBar = {
            NavigationBar(
                containerColor = SlateCard,
                modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars)
            ) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = {
                        BadgedBox(badge = {
                            if (totalUnread > 0) {
                                Badge { Text(totalUnread.toString()) }
                            }
                        }) {
                            Icon(Icons.Filled.Chat, contentDescription = "Chats")
                        }
                    },
                    label = { Text("Conversas") },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = GoldAccent,
                        selectedTextColor = GoldAccent,
                        unselectedIconColor = TextMuted,
                        unselectedTextColor = TextMuted,
                        indicatorColor = SlateCardSecondary
                    )
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Filled.People, contentDescription = "Peers") },
                    label = { Text("Vizinhos") },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = GoldAccent,
                        selectedTextColor = GoldAccent,
                        unselectedIconColor = TextMuted,
                        unselectedTextColor = TextMuted,
                        indicatorColor = SlateCardSecondary
                    )
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Filled.Hub, contentDescription = "Mesh Map") },
                    label = { Text("Rede Map") },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = GoldAccent,
                        selectedTextColor = GoldAccent,
                        unselectedIconColor = TextMuted,
                        unselectedTextColor = TextMuted,
                        indicatorColor = SlateCardSecondary
                    )
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Filled.Settings, contentDescription = "Settings") },
                    label = { Text("Perfil") },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = GoldAccent,
                        selectedTextColor = GoldAccent,
                        unselectedIconColor = TextMuted,
                        unselectedTextColor = TextMuted,
                        indicatorColor = SlateCardSecondary
                    )
                )
            }
        },
        containerColor = SlateBackground
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> ChatsTab(viewModel, listChats, listGroups)
                1 -> PeersTab(viewModel, listPeers)
                2 -> MeshMapTab(viewModel, listPeers)
                3 -> ProfileTab(viewModel, myName, myLoc)
            }
        }
    }
}

@Composable
fun ChatsTab(
    viewModel: ZungaViewModel,
    chats: List<MessageEntity>,
    groups: List<GroupEntity>
) {
    var showCreateGroupDialog by remember { mutableStateOf(false) }
    var groupInputName by remember { mutableStateOf("") }
    val unreadCounts by viewModel.unreadCounts.collectAsStateWithLifecycle()

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    Text(
                        text = "Conversas",
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextLight
                    )
                    Text(
                        text = "Rede mesh Bluetooth offline",
                        fontSize = 13.sp,
                        color = EmeraldConnected,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }

                FilledTonalButton(
                    onClick = { showCreateGroupDialog = true },
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = SlateCard,
                        contentColor = GoldAccent
                    )
                ) {
                    Icon(Icons.Filled.Add, contentDescription = "Novo Canal")
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Criar Canal")
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            HardwareStatusBanner()

            Spacer(modifier = Modifier.height(8.dp))

            // Sub title
            Text(
                text = "CANAIS PÚBLICOS (MESH)",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = TextMuted,
                letterSpacing = 1.sp,
                modifier = Modifier.padding(vertical = 8.dp)
            )

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                items(groups) { grp ->
                    val unread = unreadCounts[grp.id] ?: 0
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(SlateCard)
                            .clickable {
                                viewModel.navigateTo(ZungaScreen.ChatRoom(grp.id, grp.name, isGroup = true))
                            }
                            .padding(16.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(46.dp)
                                    .background(GoldAccent.copy(alpha = 0.15f), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Filled.Groups, contentDescription = "Grupo", tint = GoldAccent)
                            }
                            Spacer(modifier = Modifier.width(16.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = grp.name,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = TextLight
                                )
                                Text(
                                    text = "Canal público mesh",
                                    fontSize = 12.sp,
                                    color = TextMuted
                                )
                            }
                            if (unread > 0) {
                                Badge { Text(unread.toString()) }
                                Spacer(modifier = Modifier.width(8.dp))
                            }
                            Icon(Icons.Filled.ChevronRight, contentDescription = "Abrir", tint = TextMuted)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = "MENSAGENS DIRETAS",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = TextMuted,
                letterSpacing = 1.sp,
                modifier = Modifier.padding(vertical = 8.dp)
            )

            if (chats.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Filled.SmsFailed,
                            contentDescription = "Vazio",
                            tint = TextMuted,
                            modifier = Modifier.size(48.dp)
                        )
                        Text(
                            text = "Sem conversas diretas. Abra a aba 'Vizinhos' para iniciar um papo com alguém próximo!",
                            color = TextMuted,
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(24.dp)
                        )
                    }
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    items(chats.filter { !it.isGroup }) { chat ->
                        val recipientName = if (chat.senderId == viewModel.myNodeId) chat.receiverId else chat.senderName
                        val chatKey = if (chat.senderId == viewModel.myNodeId) chat.receiverId else chat.senderId
                        val unread = unreadCounts[chatKey] ?: 0
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(SlateCard)
                                .clickable {
                                    val id = if (chat.senderId == viewModel.myNodeId) chat.receiverId else chat.senderId
                                    viewModel.navigateTo(ZungaScreen.ChatRoom(id, recipientName, isGroup = false))
                                }
                                .padding(16.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(46.dp)
                                        .background(SlateCardSecondary, CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Person,
                                        contentDescription = "Avatar",
                                        tint = GoldAccent
                                    )
                                }
                                Spacer(modifier = Modifier.width(16.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = recipientName,
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = TextLight,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "Conversa",
                                            fontSize = 11.sp,
                                            color = EmeraldConnected,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                    Text(
                                        text = chat.content,
                                        fontSize = 13.sp,
                                        color = TextMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                }
                                if (unread > 0) {
                                    Badge { Text(unread.toString()) }
                                    Spacer(modifier = Modifier.width(8.dp))
                                }
                            }
                        }
                    }
                }
            }
        }

        // Dialog to create a community channel
        if (showCreateGroupDialog) {
            Dialog(onDismissRequest = { showCreateGroupDialog = false }) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(SlateCard)
                        .padding(20.dp)
                ) {
                    Column {
                        Text(
                            text = "Criar Novo Canal P2P",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextLight
                        )
                        Text(
                            text = "Canais públicos são propagados pela rede mesh local. As mensagens de canal não usam cifra ponta-a-ponta; usa conversas diretas para conteúdo privado.",
                            fontSize = 13.sp,
                            color = TextMuted,
                            modifier = Modifier.padding(top = 8.dp, bottom = 16.dp)
                        )

                        OutlinedTextField(
                            value = groupInputName,
                            onValueChange = { groupInputName = it },
                            label = { Text("Nome do Canal (ex: Mercado Asa Branca)", color = GoldAccent) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = GoldAccent,
                                unfocusedBorderColor = TextMuted,
                                focusedTextColor = TextLight,
                                unfocusedTextColor = TextLight
                            ),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(24.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = { showCreateGroupDialog = false }) {
                                Text("CANCELAR", color = TextMuted)
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Button(
                                onClick = {
                                    if (groupInputName.trim().isNotEmpty()) {
                                        viewModel.createGroupChannel(groupInputName.trim())
                                        groupInputName = ""
                                        showCreateGroupDialog = false
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = GoldAccent, contentColor = SlateBackground)
                            ) {
                                Text("CRIAR", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun HardwareStatusBanner() {
    val context = LocalContext.current
    var isBtEnabled by remember { mutableStateOf(true) }

    // Run active hardware status checks reactively
    LaunchedEffect(Unit) {
        while (true) {
            val bluetoothManager = context.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
            isBtEnabled = try {
                bluetoothManager?.adapter?.isEnabled == true
            } catch (e: SecurityException) {
                false
            }

            delay(2000)
        }
    }

    if (!isBtEnabled) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFFFFDAD6))
                .border(1.dp, Color(0xFFBA1A1A), RoundedCornerShape(12.dp))
                .padding(12.dp)
        ) {
            Text(
                text = "ALERTA: BLUETOOTH DESLIGADO",
                color = Color(0xFF410002),
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "A rede mesh offline do RedeZunga usa Bluetooth. Ativa o Bluetooth para descobrir e ligar aos vizinhos.",
                color = Color(0xFF410002),
                fontSize = 11.sp
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    onClick = {
                        try {
                            val enableBtIntent = android.content.Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)
                            context.startActivity(enableBtIntent)
                        } catch (e: Exception) {
                            Toast.makeText(context, "Ative o Bluetooth nas definições do aparelho.", Toast.LENGTH_LONG).show()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFBA1A1A)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.height(34.dp)
                ) {
                    Icon(Icons.Filled.Bluetooth, contentDescription = null, modifier = Modifier.size(16.dp), tint = Color.White)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("ATIVAR BLUETOOTH", fontSize = 10.sp, color = Color.White)
                }
            }
        }
    }
}

@Composable
fun PeersTab(viewModel: ZungaViewModel, peers: List<PeerEntity>) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Column {
            Text(
                text = "Vizinhos Próximos",
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                color = TextLight
            )
            val directCount = peers.count { it.isDirectNeighbor }
            val remoteCount = peers.count { !it.isDirectNeighbor }
            Text(
                text = when {
                    directCount > 0 && remoteCount > 0 ->
                        "$directCount ligado(s) • $remoteCount via repetidor"
                    directCount > 0 ->
                        if (directCount == 1) "1 dispositivo ligado" else "$directCount dispositivos ligados"
                    remoteCount > 0 ->
                        if (remoteCount == 1) "1 nó alcançável via repetidor" else "$remoteCount nós alcançáveis via repetidor"
                    else -> "Sem vizinhos"
                },
                fontSize = 14.sp,
                color = if (directCount > 0) EmeraldConnected else GoldAccent,
                modifier = Modifier.padding(top = 2.dp)
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        HardwareStatusBanner()

        Spacer(modifier = Modifier.height(4.dp))

        if (peers.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = GoldAccent)
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = "Escaneando vizinhos locais via Bluetooth...\nCertifique-se de que o outro dispositivo tem o RedeZunga aberto.",
                        color = TextMuted,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 24.dp)
                    )
                }
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                items(peers) { peer ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(SlateCard)
                            .padding(14.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // Status icon indicating link type
                            Box(
                                modifier = Modifier
                                    .size(46.dp)
                                    .background(SlateCardSecondary, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (peer.isDirectNeighbor) Icons.Filled.Bluetooth else Icons.Filled.Hub,
                                    contentDescription = "Tipo link",
                                    tint = if (peer.isDirectNeighbor) GoldAccent else GoldAccent.copy(alpha = 0.8f)
                                )
                            }
                            
                            Spacer(modifier = Modifier.width(14.dp))
                            
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = peer.name,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = TextLight
                                )
                                Text(
                                    text = "${peer.deviceModel} • ${peer.location}",
                                    fontSize = 12.sp,
                                    color = TextMuted
                                )
                                Row(
                                    modifier = Modifier.padding(top = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .background(
                                                if (peer.isDirectNeighbor) EmeraldConnected else GoldAccent,
                                                CircleShape
                                            )
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = if (peer.isDirectNeighbor) "Ligado por Bluetooth" else "Via repetidor",
                                        fontSize = 11.sp,
                                        color = if (peer.isDirectNeighbor) EmeraldConnected else GoldAccent,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }

                            IconButton(
                                onClick = {
                                    viewModel.navigateTo(ZungaScreen.ChatRoom(peer.id, peer.name, isGroup = false))
                                }
                            ) {
                                Icon(Icons.Filled.Chat, contentDescription = "Chat", tint = TextLight)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MeshMapTab(viewModel: ZungaViewModel, peers: List<PeerEntity>) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "Mapa da Rede Mesh",
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            color = TextLight,
            modifier = Modifier.align(Alignment.Start)
        )
        Text(
            text = "Vizinhos directos e nós alcançáveis via repetidor neste dispositivo.",
            fontSize = 12.sp,
            color = TextMuted,
            modifier = Modifier
                .align(Alignment.Start)
                .padding(bottom = 12.dp)
        )

        // Custom drawn Canvas SVG-like layout for Mesh Graph Map
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(SlateCard)
                .border(1.dp, GoldAccent.copy(alpha = 0.3f), RoundedCornerShape(16.dp))
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2, size.height / 2)
                
                // Draw local center node (Me)
                drawCircle(
                    color = GoldAccent.copy(alpha = 0.15f),
                    radius = 45f,
                    center = center
                )
                drawCircle(
                    color = GoldAccent,
                    radius = 16f,
                    center = center
                )

                // Render lines and nodes on circumference
                val numPeers = peers.size.coerceAtLeast(1)
                val radius = 170f
                val angleStep = (2 * Math.PI) / numPeers

                for (i in peers.indices) {
                    val angle = i * angleStep
                    val nodeX = (center.x + radius * Math.cos(angle)).toFloat()
                    val nodeY = (center.y + radius * Math.sin(angle)).toFloat()
                    val nodeOffset = Offset(nodeX, nodeY)

                    // Draw connecting physical lines
                    drawLine(
                        color = if (peers[i].isDirectNeighbor) GoldAccent.copy(alpha = 0.6f) else TextMuted.copy(alpha = 0.2f),
                        start = center,
                        end = nodeOffset,
                        strokeWidth = if (peers[i].isDirectNeighbor) 3f else 1f,
                        pathEffect = if (!peers[i].isDirectNeighbor) PathEffect.dashPathEffect(floatArrayOf(10f, 10f), 0f) else null
                    )

                    // Draw node circles
                    drawCircle(
                        color = if (peers[i].isDirectNeighbor) EmeraldConnected else TextMuted,
                        radius = 10f,
                        center = nodeOffset
                    )
                }
            }

            // Labels overlaid
            Text(
                text = "TU",
                color = GoldAccent,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(top = 44.dp)
            )
            
            Text(
                text = "Nós visíveis: ${peers.size}",
                color = TextLight,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .background(SlateCardSecondary, RoundedCornerShape(4.dp))
                    .padding(6.dp)
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (peers.isEmpty()) {
            Text(
                text = "Sem nós visíveis. Ativa o Bluetooth e aproxima outro dispositivo com o RedeZunga aberto.",
                color = TextMuted,
                fontSize = 12.sp,
                textAlign = TextAlign.Center
            )
        } else {
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                peers.forEach { peer ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(SlateCard)
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Bluetooth, contentDescription = null, tint = GoldAccent)
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(peer.name, color = TextLight, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Text("${peer.deviceModel} • ${peer.location}", color = TextMuted, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ProfileTab(viewModel: ZungaViewModel, name: String, location: String) {
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("Perfil do Meu Dispositivo", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = TextLight)

        // Custom info box displaying local details
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(SlateCard)
                .padding(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .background(GoldAccent.copy(alpha = 0.15f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Filled.ManageAccounts, contentDescription = "Me Details", tint = GoldAccent, modifier = Modifier.size(32.dp))
                }
                Spacer(modifier = Modifier.width(16.dp))
                Column {
                    Text(name, fontWeight = FontWeight.Bold, fontSize = 18.sp, color = TextLight)
                    Text(location, color = TextMuted, fontSize = 14.sp)
                    Text("Node ID: ${viewModel.myNodeId}", color = GoldAccent, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }

        // Encryption keys explorer panel
        Card(
            colors = CardDefaults.cardColors(containerColor = SlateCard),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "IDENTIDADE E CIFRA REDE ZUNGA",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextMuted,
                    letterSpacing = 1.sp
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "Conversas diretas usam E2EE (ECDH P-256 + AES-256-GCM). A chave pública do vizinho é fixada no primeiro handshake Bluetooth (TOFU). Os canais de grupo são públicos.",
                    fontSize = 12.sp,
                    color = TextMuted
                )
                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(SlateCardSecondary, RoundedCornerShape(8.dp))
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Chave pública",
                            fontSize = 10.sp,
                            color = TextMuted
                        )
                        Text(
                            text = viewModel.publicKeyStr.take(46) + "...",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = TextLight
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Fingerprint",
                            fontSize = 10.sp,
                            color = TextMuted
                        )
                        Text(
                            text = viewModel.identityFingerprint,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp,
                            color = TextLight
                        )
                    }
                    IconButton(
                        onClick = {
                            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                            clipboard?.setPrimaryClip(
                                android.content.ClipData.newPlainText("Chave pública Rede Zunga", viewModel.publicKeyStr)
                            )
                            Toast.makeText(context, "Chave pública copiada para área de transferência!", Toast.LENGTH_SHORT).show()
                        }
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "Copiar", tint = GoldAccent)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.weight(1f))
    }
}

@Composable
fun InAppNotificationHost(viewModel: ZungaViewModel) {
    val alert by viewModel.inAppAlert.collectAsStateWithLifecycle()
    val current = alert

    LaunchedEffect(current?.alertId) {
        val shown = current ?: return@LaunchedEffect
        delay(6000)
        viewModel.dismissAlert(shown.alertId)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        contentAlignment = Alignment.TopCenter
    ) {
        AnimatedVisibility(visible = current != null, enter = fadeIn(), exit = fadeOut()) {
            if (current != null) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .clickable { viewModel.openAlert(current) },
                    colors = CardDefaults.cardColors(containerColor = SlateCard),
                    elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Notifications, contentDescription = null, tint = GoldAccent)
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (current.isGroup) "Canal público • ${current.senderName}" else current.senderName,
                                color = TextLight,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = current.content,
                                color = TextMuted,
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Abrir", color = GoldAccent, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
fun ChatRoomScreen(
    viewModel: ZungaViewModel,
    id: String,
    name: String,
    isGroup: Boolean
) {
    val messages by viewModel.activeChatMessages.collectAsStateWithLifecycle()
    var inputMsgField by remember { mutableStateOf("") }
    
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SlateBackground)
    ) {
        // Chat screen custom Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SlateCard)
                .padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { viewModel.navigateTo(ZungaScreen.Dashboard) }) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "Voltar", tint = TextLight)
            }
            
            Spacer(modifier = Modifier.width(6.dp))

            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(SlateCardSecondary, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isGroup) Icons.Filled.Groups else Icons.Filled.Person,
                    contentDescription = "Avatar",
                    tint = GoldAccent
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextLight,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (isGroup) "Canal Público Mesh" else "Criptografada ponta-a-ponta",
                    fontSize = 11.sp,
                    color = if (isGroup) GoldAccent else EmeraldConnected,
                    fontWeight = FontWeight.SemiBold
                )
            }

        }

        // Messages list
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(messages) { msg ->
                val isMyMessage = msg.senderId == viewModel.myNodeId
                
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (isMyMessage) Arrangement.End else Arrangement.Start
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.82f)
                            .wrapContentWidth(align = if (isMyMessage) Alignment.End else Alignment.Start)
                            .clip(
                                RoundedCornerShape(
                                    topStart = 16.dp,
                                    topEnd = 16.dp,
                                    bottomStart = if (isMyMessage) 16.dp else 0.dp,
                                    bottomEnd = if (isMyMessage) 0.dp else 16.dp
                                )
                            )
                            .background(if (isMyMessage) GoldAccent else SlateCard)
                            .padding(12.dp)
                    ) {
                        Column {
                            if (!isMyMessage && isGroup) {
                                Text(
                                    text = msg.senderName,
                                    fontSize = 11.sp,
                                    color = GoldAccent,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(bottom = 2.dp)
                                )
                            }
                            Text(
                                text = msg.content,
                                fontSize = 14.sp,
                                color = if (isMyMessage) SlateBackground else TextLight
                            )
                            
                            Row(
                                modifier = Modifier
                                    .padding(top = 4.dp)
                                    .align(Alignment.End),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = if (isMyMessage) {
                                        when (msg.status) {
                                            "DELIVERED" -> "entregue"
                                            "SENT" -> "enviada"
                                            else -> "pendente"
                                        }
                                    } else if (msg.hopCount > 0) {
                                        "via repetidor (saltos: ${msg.hopCount})"
                                    } else {
                                        "directo"
                                    },
                                    fontSize = 9.sp,
                                    color = if (isMyMessage) SlateBackground.copy(alpha = 0.5f) else TextMuted
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                // Delivery Tick marks
                                Icon(
                                    imageVector = if (msg.status == "DELIVERED") Icons.Filled.DoneAll else Icons.Filled.Done,
                                    contentDescription = msg.status,
                                    tint = if (isMyMessage) SlateBackground.copy(alpha = 0.7f) else EmeraldConnected,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Messages inputs bar bottom
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SlateCard)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = inputMsgField,
                onValueChange = { inputMsgField = it },
                placeholder = { Text("Digita uma mensagem offline...", color = TextMuted) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent,
                    focusedTextColor = TextLight,
                    unfocusedTextColor = TextLight
                ),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier
                    .weight(1f)
                    .background(SlateCardSecondary, RoundedCornerShape(24.dp)),
                singleLine = true
            )

            Spacer(modifier = Modifier.width(8.dp))

            FloatingActionButton(
                onClick = {
                    if (inputMsgField.trim().isNotEmpty()) {
                        viewModel.sendTextMessage(inputMsgField.trim())
                        inputMsgField = ""
                    }
                },
                containerColor = GoldAccent,
                contentColor = SlateBackground,
                shape = CircleShape,
                modifier = Modifier.size(44.dp)
            ) {
                Icon(Icons.Filled.Send, contentDescription = "Enviar", modifier = Modifier.size(18.dp))
            }
        }
    }
}
