package com.example.network.transport

import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import com.example.data.database.PeerEntity
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * BluetoothMeshTransport
 * Experimental transport layer dedicated EXCLUSIVELY to Bluetooth Mesh multi-hop relay.
 * No Wi-Fi, No Wi-Fi Direct, No IP 192.168.49.x, No Hotspot.
 */
class BluetoothMeshTransport(
    private val context: Context,
    private val scope: CoroutineScope,
    private val myNodeId: String,
    private val myNodeName: String,
    private val onPeersDiscovered: (List<PeerEntity>) -> Unit,
    private val onPacketReceived: (packet: JSONObject) -> Unit,
    private val onStateChanged: (String) -> Unit
) {
    private val TAG = "BluetoothMesh"

    // Custom UUIDs for Rede Zunga Bluetooth Mesh
    private val SERVICE_UUID = UUID.fromString("0000fe9f-0000-1000-8000-00805f9b34fb")
    private val RFCOMM_UUID = UUID.fromString("a1818100-36ba-48d8-9df2-46823901bc02")

    private val bluetoothManager by lazy { context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager }
    private val bluetoothAdapter by lazy { bluetoothManager?.adapter }

    private var serverSocket: BluetoothServerSocket? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var scanCallback: ScanCallback? = null

    private var isRunning = false
    private var periodicRetryJob: Job? = null

    // Active connected peer channels
    data class ConnectedPeerChannel(
        val peerNodeId: String,
        val peerName: String,
        val device: BluetoothDevice,
        val socket: BluetoothSocket,
        val writer: PrintWriter,
        val reader: BufferedReader
    )

    private val activeConnections = ConcurrentHashMap<String, ConnectedPeerChannel>()
    private val discoveredPeerEntities = ConcurrentHashMap<String, PeerEntity>()
    private val discoveredBluetoothDevices = ConcurrentHashMap<String, BluetoothDevice>()

    // Deduplication of processed mesh packets
    private val processedPacketIds = ConcurrentHashMap.newKeySet<String>()

    fun start() {
        if (isRunning) return
        isRunning = true
        Log.d(TAG, "[BluetoothMesh] Node started: $myNodeName ($myNodeId)")
        onStateChanged("BLUETOOTH_MESH_ACTIVE")

        startRfcommServer()
        startBleAdvertising()
        startBleScanning()
        checkBondedDevices()
        startPeriodicConnectionRetry()
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        Log.d(TAG, "[BluetoothMesh] Stopping Bluetooth Mesh transport...")

        periodicRetryJob?.cancel()

        try {
            serverSocket?.close()
            serverSocket = null

            advertiseCallback?.let { bluetoothAdapter?.bluetoothLeAdvertiser?.stopAdvertising(it) }
            scanCallback?.let { bluetoothAdapter?.bluetoothLeScanner?.stopScan(it) }
        } catch (e: SecurityException) {
            Log.e(TAG, "[BluetoothMesh] Security Exception during stop", e)
        } catch (e: Exception) {
            Log.e(TAG, "[BluetoothMesh] Error stopping services", e)
        }

        activeConnections.values.forEach { peer ->
            try { peer.socket.close() } catch (_: Exception) {}
        }
        activeConnections.clear()
        discoveredPeerEntities.clear()
        discoveredBluetoothDevices.clear()
        onStateChanged("BLUETOOTH_MESH_STOPPED")
    }

    /**
     * Check paired Bluetooth devices and attempt connection (only added to UI after Handshake succeeds)
     */
    private fun checkBondedDevices() {
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled) return

        try {
            adapter.bondedDevices?.forEach { device ->
                val peerNodeId = "bt-${device.address.replace(":", "").lowercase()}"
                val peerName = try { device.name ?: "Zunga BT Node" } catch (_: SecurityException) { "Zunga BT Node" }

                discoveredBluetoothDevices[peerNodeId] = device
                Log.d(TAG, "[BluetoothMesh] Checking paired device: $peerName ($peerNodeId)")

                if (!activeConnections.containsKey(peerNodeId)) {
                    if (myNodeId.compareTo(peerNodeId) < 0) {
                        connectToPeerDevice(device, peerNodeId, peerName)
                    }
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "[BluetoothMesh] Permission missing for bondedDevices", e)
        }
    }

    /**
     * 1. Start RFCOMM Bluetooth Server Socket listening for incoming connections
     */
    private fun startRfcommServer() {
        scope.launch(Dispatchers.IO) {
            val adapter = bluetoothAdapter ?: return@launch
            if (!adapter.isEnabled) return@launch

            try {
                serverSocket = adapter.listenUsingInsecureRfcommWithServiceRecord("ZungaMeshBT", RFCOMM_UUID)
                Log.d(TAG, "[BluetoothMesh] RFCOMM ServerSocket listening on $RFCOMM_UUID")

                while (isActive && isRunning) {
                    val socket = serverSocket?.accept() ?: break
                    launch { handleIncomingSocket(socket) }
                }
            } catch (e: SecurityException) {
                Log.e(TAG, "[BluetoothMesh] Permission missing for RFCOMM server", e)
            } catch (e: Exception) {
                if (isRunning) Log.e(TAG, "[BluetoothMesh] Error in RFCOMM ServerSocket loop", e)
            }
        }
    }

    /**
     * Handle incoming RFCOMM connection
     */
    private suspend fun handleIncomingSocket(socket: BluetoothSocket) = withContext(Dispatchers.IO) {
        try {
            val reader = BufferedReader(InputStreamReader(socket.inputStream))
            val writer = PrintWriter(socket.outputStream, true)

            // Step A: Send Handshake
            val handshakeOut = JSONObject().apply {
                put("type", "HANDSHAKE")
                put("nodeId", myNodeId)
                put("name", myNodeName)
                put("deviceModel", Build.MODEL)
            }
            writer.println(handshakeOut.toString())

            // Step B: Receive Handshake
            val line = reader.readLine() ?: return@withContext
            val packet = JSONObject(line)

            if (packet.optString("type") == "HANDSHAKE") {
                val peerNodeId = packet.getString("nodeId")
                val peerName = packet.getString("name")

                Log.d(TAG, "[BluetoothMesh] Peer connected: $peerName ($peerNodeId)")

                val channel = ConnectedPeerChannel(
                    peerNodeId = peerNodeId,
                    peerName = peerName,
                    device = socket.remoteDevice,
                    socket = socket,
                    writer = writer,
                    reader = reader
                )
                activeConnections[peerNodeId] = channel

                val peerEntity = PeerEntity(
                    id = peerNodeId,
                    name = peerName,
                    deviceModel = packet.optString("deviceModel", "Bluetooth Mesh Node"),
                    location = "Alcance Bluetooth",
                    isDirectNeighbor = true,
                    connectionType = "BLUETOOTH"
                )
                discoveredPeerEntities[peerNodeId] = peerEntity
                onPeersDiscovered(discoveredPeerEntities.values.toList())

                // Listen continuously for incoming packet lines
                while (isActive && isRunning && socket.isConnected) {
                    val streamLine = reader.readLine() ?: break
                    val streamPacket = JSONObject(streamLine)
                    handleIncomingPacket(streamPacket)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "[BluetoothMesh] RFCOMM socket disconnected or error", e)
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    /**
     * Connect to discovered Bluetooth device using RFCOMM socket with fallbacks
     */
    private fun connectToPeerDevice(device: BluetoothDevice, peerNodeId: String, peerName: String) {
        if (activeConnections.containsKey(peerNodeId)) return

        scope.launch(Dispatchers.IO) {
            var socket: BluetoothSocket? = null
            try {
                Log.d(TAG, "[BluetoothMesh] Connecting to peer: $peerName ($peerNodeId)")
                
                try {
                    socket = device.createInsecureRfcommSocketToServiceRecord(RFCOMM_UUID)
                    socket.connect()
                } catch (e: Exception) {
                    Log.w(TAG, "[BluetoothMesh] Insecure RFCOMM failed for $peerName, trying secure RFCOMM: ${e.message}")
                    try {
                        socket = device.createRfcommSocketToServiceRecord(RFCOMM_UUID)
                        socket.connect()
                    } catch (e2: Exception) {
                        Log.w(TAG, "[BluetoothMesh] Secure RFCOMM failed, trying reflection fallback: ${e2.message}")
                        val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                        socket = method.invoke(device, 1) as BluetoothSocket
                        socket.connect()
                    }
                }

                val writer = PrintWriter(socket.outputStream, true)
                val reader = BufferedReader(InputStreamReader(socket.inputStream))

                // Exchange handshake
                val handshakeInLine = reader.readLine() ?: return@launch
                val handshakeIn = JSONObject(handshakeInLine)

                if (handshakeIn.optString("type") == "HANDSHAKE") {
                    val remoteNodeId = handshakeIn.getString("nodeId")
                    val remoteName = handshakeIn.getString("name")

                    // Reply handshake
                    val handshakeOut = JSONObject().apply {
                        put("type", "HANDSHAKE")
                        put("nodeId", myNodeId)
                        put("name", myNodeName)
                        put("deviceModel", Build.MODEL)
                    }
                    writer.println(handshakeOut.toString())

                    Log.d(TAG, "[BluetoothMesh] Peer connected: $remoteName ($remoteNodeId)")

                    val channel = ConnectedPeerChannel(
                        peerNodeId = remoteNodeId,
                        peerName = remoteName,
                        device = device,
                        socket = socket,
                        writer = writer,
                        reader = reader
                    )
                    activeConnections[remoteNodeId] = channel
                    // Map MAC-based peerNodeId to actual remoteNodeId as well
                    activeConnections[peerNodeId] = channel

                    val peerEntity = PeerEntity(
                        id = remoteNodeId,
                        name = remoteName,
                        deviceModel = handshakeIn.optString("deviceModel", "Bluetooth Mesh Node"),
                        location = "Alcance Bluetooth",
                        isDirectNeighbor = true,
                        connectionType = "BLUETOOTH"
                    )
                    discoveredPeerEntities[remoteNodeId] = peerEntity
                    discoveredPeerEntities[peerNodeId] = peerEntity
                    onPeersDiscovered(discoveredPeerEntities.values.toList())

                    // Listen for incoming packets
                    while (isActive && isRunning && socket.isConnected) {
                        val streamLine = reader.readLine() ?: break
                        val streamPacket = JSONObject(streamLine)
                        handleIncomingPacket(streamPacket)
                    }
                }
            } catch (e: SecurityException) {
                Log.e(TAG, "[BluetoothMesh] Security exception when connecting to $peerName", e)
            } catch (e: Exception) {
                Log.w(TAG, "[BluetoothMesh] Failed to connect via RFCOMM to $peerName: ${e.message}")
            } finally {
                if (!activeConnections.containsKey(peerNodeId)) {
                    try { socket?.close() } catch (_: Exception) {}
                }
            }
        }
    }

    /**
     * 2. BLE Advertising with Scan Response for 31-byte limit optimization
     */
    private fun startBleAdvertising() {
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled) return
        val advertiser = adapter.bluetoothLeAdvertiser ?: return

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        // Split device name into primary data and Service UUID into Scan Response to stay within 31 bytes
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        val scanResponse = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                Log.d(TAG, "[BluetoothMesh] BLE Advertising started successfully")
            }
            override fun onStartFailure(errorCode: Int) {
                Log.e(TAG, "[BluetoothMesh] BLE Advertising failed: $errorCode")
            }
        }
        advertiseCallback = callback
        try {
            advertiser.startAdvertising(settings, data, scanResponse, callback)
        } catch (e: SecurityException) {
            Log.e(TAG, "[BluetoothMesh] Permission missing for BLE advertise", e)
        }
    }

    /**
     * 3. BLE Scanning (Discovers all nearby BLE devices and attempts RFCOMM connection)
     */
    private fun startBleScanning() {
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled) return
        val scanner = adapter.bluetoothLeScanner ?: return

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device ?: return

                var devName = ""
                try {
                    devName = device.name ?: ""
                } catch (_: SecurityException) {}

                if (devName.isBlank()) {
                    try {
                        devName = result.scanRecord?.deviceName ?: ""
                    } catch (_: SecurityException) {}
                }

                val peerName = if (devName.isNotEmpty()) devName else "Zunga BT Node"
                val peerNodeId = "bt-${device.address.replace(":", "").lowercase()}"

                discoveredBluetoothDevices[peerNodeId] = device

                Log.d(TAG, "[BluetoothMesh] Peer discovered: $peerName ($peerNodeId)")

                val peerEntity = PeerEntity(
                    id = peerNodeId,
                    name = peerName,
                    deviceModel = "BLE Node [${device.address}]",
                    location = "Alcance Bluetooth",
                    isDirectNeighbor = true,
                    connectionType = "BLUETOOTH"
                )
                discoveredPeerEntities[peerNodeId] = peerEntity
                onPeersDiscovered(discoveredPeerEntities.values.toList())

                // Tie-breaker: lexicographical order on node IDs to prevent cross-connect loop
                if (!activeConnections.containsKey(peerNodeId)) {
                    if (myNodeId.compareTo(peerNodeId) < 0) {
                        connectToPeerDevice(device, peerNodeId, peerName)
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.e(TAG, "[BluetoothMesh] BLE Scan failed: $errorCode")
            }
        }
        scanCallback = callback
        try {
            scanner.startScan(null, settings, callback)
        } catch (e: SecurityException) {
            Log.e(TAG, "[BluetoothMesh] Permission missing for BLE scan", e)
        }
    }

    /**
     * Periodic retry for disconnected peers
     */
    private fun startPeriodicConnectionRetry() {
        periodicRetryJob?.cancel()
        periodicRetryJob = scope.launch {
            while (isActive && isRunning) {
                delay(12000L)
                discoveredBluetoothDevices.forEach { (peerNodeId, device) ->
                    if (!activeConnections.containsKey(peerNodeId)) {
                        if (myNodeId.compareTo(peerNodeId) < 0) {
                            val name = discoveredPeerEntities[peerNodeId]?.name ?: "Zunga BT Node"
                            connectToPeerDevice(device, peerNodeId, name)
                        }
                    }
                }
            }
        }
    }

    /**
     * Send packet locally generated by Node A
     */
    fun sendLocalPacket(packetContent: String, destinationNodeId: String): JSONObject {
        val packetId = UUID.randomUUID().toString().take(8)
        val packet = JSONObject().apply {
            put("type", "CHAT")
            put("packetId", packetId)
            put("sourceNodeId", myNodeId)
            put("sourceName", myNodeName)
            put("destinationNodeId", destinationNodeId)
            put("payload", packetContent)
            put("ttl", 5)
            put("hopCount", 1)
            put("visitedNodes", JSONArray().apply { put(myNodeId) })
            put("timestamp", System.currentTimeMillis())
        }

        processedPacketIds.add(packetId)

        Log.d(TAG, "[BluetoothMesh] Sending packet\npacketId=$packetId\nsource=$myNodeId\ndestination=$destinationNodeId\nttl=5\npayload=$packetContent")

        // Transmit out over all active RFCOMM connections
        broadcastPacket(packet, senderPeerNodeId = myNodeId)
        return packet
    }

    /**
     * Handle incoming packet (Node B or Node C)
     */
    private fun handleIncomingPacket(packet: JSONObject) {
        val packetId = packet.optString("packetId", "")
        val sourceNodeId = packet.optString("sourceNodeId", "")
        val destinationNodeId = packet.optString("destinationNodeId", "")
        val payload = packet.optString("payload", "")
        val ttl = packet.optInt("ttl", 5)
        val hopCount = packet.optInt("hopCount", 1)

        if (packetId.isEmpty()) return

        // Deduplication check
        if (!processedPacketIds.add(packetId)) {
            Log.d(TAG, "[BluetoothMesh] Duplicate packet $packetId ignored.")
            return
        }

        val visitedArray = packet.optJSONArray("visitedNodes") ?: JSONArray()

        val isForMe = (destinationNodeId == myNodeId || destinationNodeId.isEmpty())

        if (isForMe) {
            Log.d(TAG, "[BluetoothMesh] Packet delivered\npacketId=$packetId\nsource=$sourceNodeId\ndestination=$destinationNodeId\nhops=$hopCount\npayload=$payload")
            onPacketReceived(packet)
        } else {
            // Node B acting as Multi-hop Relay!
            Log.d(TAG, "[BluetoothMesh] Packet received\npacketId=$packetId\nsource=$sourceNodeId\ndestination=$destinationNodeId\nttl=$ttl")

            val newTtl = ttl - 1
            if (newTtl <= 0) {
                Log.d(TAG, "[BluetoothMesh] TTL expired for packet $packetId. Dropping.")
                return
            }

            val newHopCount = hopCount + 1
            packet.put("ttl", newTtl)
            packet.put("hopCount", newHopCount)
            visitedArray.put(myNodeId)
            packet.put("visitedNodes", visitedArray)

            // Relay to connected peers not in visited list
            activeConnections.values.forEach { peerChannel ->
                var visited = false
                for (i in 0 until visitedArray.length()) {
                    if (visitedArray.getString(i) == peerChannel.peerNodeId) {
                        visited = true
                        break
                    }
                }
                if (!visited && peerChannel.peerNodeId != sourceNodeId) {
                    Log.d(TAG, "[BluetoothMesh] Relaying packet\npacketId=$packetId\nnextHop=${peerChannel.peerName}\nttl=$newTtl")
                    try {
                        peerChannel.writer.println(packet.toString())
                    } catch (e: Exception) {
                        Log.e(TAG, "[BluetoothMesh] Failed to relay packet $packetId to ${peerChannel.peerName}", e)
                    }
                }
            }
        }
    }

    /**
     * Broadcast packet to connected Bluetooth peers
     */
    private fun broadcastPacket(packet: JSONObject, senderPeerNodeId: String) {
        if (activeConnections.isEmpty()) {
            Log.w(TAG, "[BluetoothMesh] Cannot broadcast packet: 0 active Bluetooth connections!")
        }

        activeConnections.values.forEach { peerChannel ->
            if (peerChannel.peerNodeId != senderPeerNodeId) {
                try {
                    peerChannel.writer.println(packet.toString())
                    Log.d(TAG, "[BluetoothMesh] Transmitted packet line to ${peerChannel.peerName} (${peerChannel.peerNodeId})")
                } catch (e: Exception) {
                    Log.e(TAG, "[BluetoothMesh] Failed to transmit packet to ${peerChannel.peerName}", e)
                }
            }
        }
    }
}
