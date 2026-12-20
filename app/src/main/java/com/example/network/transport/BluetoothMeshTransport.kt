package com.example.network.transport

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import com.example.network.MeshTransport
import com.example.network.TransportPeer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Bluetooth link layer for Rede Zunga v1.
 *
 * - BLE advertising/scanning is used only to discover nearby Zunga devices.
 * - Classic RFCOMM is used for the actual data channel.
 * - Peers only become visible to the application after a successful handshake.
 * - A node keeps at most one connection per remote node ID; when two nodes
 *   connect to each other simultaneously, the connection initiated by the
 *   lexicographically lower node ID wins.
 *
 * The transport is deliberately unaware of encryption, routing or TTL.
 */
class BluetoothMeshTransport(
    private val context: Context,
    private val scope: CoroutineScope,
    private val myNodeIdProvider: () -> String,
    private val myNodeNameProvider: () -> String,
    private val myPublicKeyProvider: () -> String,
    private val myLocationProvider: () -> String,
    private val onPeerConnected: (TransportPeer) -> Unit,
    private val onPeerDisconnected: (String) -> Unit,
    private val onPacketReceived: (fromPeerId: String, payload: String) -> Unit,
    private val onStateChanged: (String) -> Unit
) : MeshTransport {
    private val tag = "BluetoothMesh"
    private val serviceUuid = UUID.fromString("0000fe9f-0000-1000-8000-00805f9b34fb")
    private val rfcommUuid = UUID.fromString("a1818100-36ba-48d8-9df2-46823901bc02")

    private data class ConnectedPeerChannel(
        val peerNodeId: String,
        val peerName: String,
        val device: BluetoothDevice,
        val socket: BluetoothSocket,
        val writer: PrintWriter,
        val reader: BufferedReader,
        val isInitiator: Boolean
    )

    private val bluetoothManager: BluetoothManager? by lazy {
        context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    }

    private val lock = Any()
    private val activeConnections = HashMap<String, ConnectedPeerChannel>()
    private val discoveredDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val lastAttemptAt = ConcurrentHashMap<String, Long>()
    private val connectingAddresses = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var running = false
    private var serverSocket: BluetoothServerSocket? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var scanCallback: ScanCallback? = null
    private var periodicRetryJob: Job? = null
    private var scanJob: Job? = null

    private fun adapter(): BluetoothAdapter? = try {
        bluetoothManager?.adapter
    } catch (e: SecurityException) {
        Log.w(tag, "Sem permissão para obter o adaptador Bluetooth", e)
        null
    }

    override fun isRunning(): Boolean = running

    override fun start(): Boolean {
        if (running) return true
        val bluetoothAdapter = adapter()
        if (bluetoothAdapter == null) {
            onStateChanged("BLUETOOTH_UNAVAILABLE")
            return false
        }
        val enabled = try {
            bluetoothAdapter.isEnabled
        } catch (e: SecurityException) {
            Log.w(tag, "Sem permissão para consultar o estado do Bluetooth", e)
            false
        }
        if (!enabled) {
            onStateChanged("BLUETOOTH_OFF")
            return false
        }

        running = true
        onStateChanged("STARTING")
        return try {
            startRfcommServer(bluetoothAdapter)
            startBleAdvertising(bluetoothAdapter)
            startBleScanning(bluetoothAdapter)
            checkBondedDevices(bluetoothAdapter)
            startPeriodicRetry()
            onStateChanged("RUNNING")
            true
        } catch (e: SecurityException) {
            Log.e(tag, "Permissões Bluetooth em falta ao iniciar o transporte", e)
            stop()
            onStateChanged("PERMISSION_MISSING")
            false
        } catch (e: Exception) {
            Log.e(tag, "Erro ao iniciar o transporte Bluetooth", e)
            stop()
            false
        }
    }

    override fun stop() {
        if (!running) return
        running = false
        periodicRetryJob?.cancel()
        periodicRetryJob = null
        scanJob?.cancel()
        scanJob = null

        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null

        try {
            val bluetoothAdapter = adapter()
            advertiseCallback?.let { callback ->
                bluetoothAdapter?.bluetoothLeAdvertiser?.stopAdvertising(callback)
            }
            scanCallback?.let { callback ->
                bluetoothAdapter?.bluetoothLeScanner?.stopScan(callback)
            }
        } catch (e: SecurityException) {
            Log.w(tag, "Sem permissão ao parar anúncio/scan BLE", e)
        } catch (e: Exception) {
            Log.w(tag, "Erro ao parar anúncio/scan BLE", e)
        }
        advertiseCallback = null
        scanCallback = null

        val channels: List<ConnectedPeerChannel>
        val peerIds: List<String>
        synchronized(lock) {
            channels = activeConnections.values.toList()
            peerIds = activeConnections.keys.toList()
            activeConnections.clear()
        }
        channels.forEach { closeSocket(it.socket) }
        peerIds.forEach { onPeerDisconnected(it) }

        discoveredDevices.clear()
        connectingAddresses.clear()
        lastAttemptAt.clear()
        onStateChanged("STOPPED")
    }

    override fun sendToAll(payload: String, excludePeerIds: Set<String>): Int {
        val snapshot = synchronized(lock) { activeConnections.values.toList() }
        var sent = 0
        snapshot.forEach { channel ->
            if (channel.peerNodeId in excludePeerIds) return@forEach
            try {
                channel.writer.println(payload)
                if (channel.writer.checkError()) {
                    closeSocket(channel.socket)
                } else {
                    sent++
                }
            } catch (e: Exception) {
                Log.w(tag, "Falha ao enviar para ${channel.peerName}; a fechar canal", e)
                closeSocket(channel.socket)
            }
        }
        return sent
    }

    override fun disconnect(nodeId: String) {
        val channel = synchronized(lock) { activeConnections.remove(nodeId) }
        if (channel != null) {
            closeSocket(channel.socket)
            onPeerDisconnected(nodeId)
        }
    }

    private fun startRfcommServer(bluetoothAdapter: BluetoothAdapter) {
        scope.launch(Dispatchers.IO) {
            try {
                val server = bluetoothAdapter.listenUsingInsecureRfcommWithServiceRecord(
                    "ZungaMeshBT",
                    rfcommUuid
                )
                serverSocket = server
                if (!running) {
                    closeSocket(server)
                    return@launch
                }
                Log.d(tag, "[BluetoothMesh] Servidor RFCOMM à escuta")
                while (running) {
                    val socket = try {
                        server.accept()
                    } catch (e: Exception) {
                        if (running) Log.w(tag, "Servidor RFCOMM terminou: ${e.message}")
                        break
                    }
                    scope.launch(Dispatchers.IO) { handleConnectedSocket(socket, isInitiator = false) }
                }
            } catch (e: SecurityException) {
                Log.e(tag, "Permissão em falta para o servidor RFCOMM", e)
                onStateChanged("PERMISSION_MISSING")
            } catch (e: Exception) {
                Log.e(tag, "Erro no servidor RFCOMM", e)
            }
        }
    }

    private fun handleConnectedSocket(socket: BluetoothSocket, isInitiator: Boolean) {
        val remoteAddress = socket.remoteDevice.address
        var installed: ConnectedPeerChannel? = null
        try {
            val reader = BufferedReader(InputStreamReader(socket.inputStream))
            val writer = PrintWriter(socket.outputStream, true)

            val handshakeOut = JSONObject().apply {
                put("type", "HANDSHAKE")
                put("protocol", "zunga-v1")
                put("nodeId", myNodeIdProvider())
                put("name", myNodeNameProvider())
                put("deviceModel", Build.MODEL)
                put("location", myLocationProvider())
                put("publicKey", myPublicKeyProvider())
            }
            writer.println(handshakeOut.toString())

            val line = reader.readLine() ?: return
            val handshakeIn = try {
                JSONObject(line)
            } catch (e: Exception) {
                Log.w(tag, "Handshake inválido recebido; a ignorar ligação", e)
                return
            }
            if (handshakeIn.optString("type") != "HANDSHAKE") return

            val remoteNodeId = handshakeIn.optString("nodeId")
            val remoteName = handshakeIn.optString("name").ifBlank { "Zunga BT Node" }
            val remotePublicKey = handshakeIn.optString("publicKey")
            if (remoteNodeId.isBlank() || remotePublicKey.isBlank() || remoteNodeId == myNodeIdProvider()) {
                Log.w(tag, "Handshake incompleto ou nó próprio; a ignorar ligação")
                return
            }

            val channel = ConnectedPeerChannel(
                peerNodeId = remoteNodeId,
                peerName = remoteName,
                device = socket.remoteDevice,
                socket = socket,
                writer = writer,
                reader = reader,
                isInitiator = isInitiator
            )
            if (!installChannel(channel)) {
                return
            }
            installed = channel

            onPeerConnected(
                TransportPeer(
                    nodeId = remoteNodeId,
                    name = remoteName,
                    deviceModel = handshakeIn.optString("deviceModel", "Bluetooth Mesh Node"),
                    location = handshakeIn.optString("location", "Alcance Bluetooth"),
                    publicKey = remotePublicKey
                )
            )

            while (running) {
                val streamLine = try {
                    reader.readLine()
                } catch (e: Exception) {
                    null
                } ?: break
                onPacketReceived(remoteNodeId, streamLine)
            }
        } catch (e: SecurityException) {
            Log.w(tag, "Permissão em falta na ligação Bluetooth", e)
        } catch (e: Exception) {
            Log.w(tag, "Ligação Bluetooth terminou: ${e.message}")
        } finally {
            closeSocket(socket)
            connectingAddresses.remove(remoteAddress)
            lastAttemptAt[remoteAddress] = System.currentTimeMillis()
            installed?.let { removeChannel(it) }
        }
    }

    /**
     * Installs a channel if there is no existing one. If two connections exist
     * for the same node ID, the connection initiated by the lower node ID wins.
     */
    private fun installChannel(channel: ConnectedPeerChannel): Boolean {
        var replaced: ConnectedPeerChannel? = null
        val accepted = synchronized(lock) {
            val existing = activeConnections[channel.peerNodeId]
            if (existing == null) {
                activeConnections[channel.peerNodeId] = channel
                true
            } else if (existing.socket !== channel.socket) {
                val lowerNodeInitiates = myNodeIdProvider().compareTo(channel.peerNodeId) < 0
                val keepsNew = lowerNodeInitiates == channel.isInitiator
                if (keepsNew) {
                    activeConnections[channel.peerNodeId] = channel
                    replaced = existing
                    true
                } else {
                    false
                }
            } else {
                false
            }
        }
        replaced?.let {
            Log.d(tag, "Ligação duplicada para ${it.peerName}; a manter a iniciada pelo nó de ID menor")
            closeSocket(it.socket)
        }
        return accepted
    }

    private fun removeChannel(channel: ConnectedPeerChannel) {
        val removed = synchronized(lock) {
            if (activeConnections[channel.peerNodeId] === channel) {
                activeConnections.remove(channel.peerNodeId)
                true
            } else {
                false
            }
        }
        if (removed) {
            onPeerDisconnected(channel.peerNodeId)
        }
    }

    private fun connectToDevice(device: BluetoothDevice, address: String) {
        if (!running) return
        if (connectingAddresses.contains(address)) return
        if (hasActiveChannelForAddress(address)) return
        val now = System.currentTimeMillis()
        if (now - (lastAttemptAt[address] ?: 0L) < RETRY_COOLDOWN_MS) return
        connectingAddresses.add(address)
        lastAttemptAt[address] = now

        scope.launch(Dispatchers.IO) {
            var socket: BluetoothSocket? = null
            var timeoutJob: Job? = null
            try {
                val bluetoothAdapter = adapter() ?: return@launch
                val candidate = device.createInsecureRfcommSocketToServiceRecord(rfcommUuid)
                socket = candidate
                try {
                    bluetoothAdapter.cancelDiscovery()
                } catch (_: Exception) {
                }
                timeoutJob = scope.launch {
                    delay(CONNECT_TIMEOUT_MS)
                    closeSocket(candidate)
                }
                candidate.connect()
                timeoutJob.cancel()
                handleConnectedSocket(candidate, isInitiator = true)
            } catch (e: SecurityException) {
                Log.w(tag, "Permissão em falta ao ligar a $address", e)
            } catch (e: Exception) {
                Log.d(tag, "Ligação RFCOMM falhou para $address: ${e.message}")
            } finally {
                timeoutJob?.cancel()
                closeSocket(socket)
                connectingAddresses.remove(address)
            }
        }
    }

    private fun hasActiveChannelForAddress(address: String): Boolean = synchronized(lock) {
        activeConnections.values.any { it.device.address == address }
    }

    private fun startBleAdvertising(bluetoothAdapter: BluetoothAdapter) {
        val advertiser = bluetoothAdapter.bluetoothLeAdvertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        // Advertise only the Zunga service UUID in the primary packet; put the
        // device name in the scan response so the 31-byte advertisement fits.
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(serviceUuid))
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                Log.d(tag, "[BluetoothMesh] Anúncio BLE iniciado")
            }

            override fun onStartFailure(errorCode: Int) {
                Log.e(tag, "[BluetoothMesh] Anúncio BLE falhou: $errorCode")
            }
        }
        advertiseCallback = callback
        try {
            advertiser.startAdvertising(settings, data, scanResponse, callback)
        } catch (e: SecurityException) {
            Log.w(tag, "Permissão em falta para anunciar por BLE", e)
        }
    }

    private fun startBleScanning(bluetoothAdapter: BluetoothAdapter) {
        val scanner = bluetoothAdapter.bluetoothLeScanner ?: return
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (!running) return
                val device = result.device ?: return
                val record = result.scanRecord
                val hasServiceUuid = record?.serviceUuids.orEmpty().contains(ParcelUuid(serviceUuid))
                val deviceName = try {
                    device.name ?: record?.deviceName ?: ""
                } catch (e: SecurityException) {
                    try {
                        record?.deviceName ?: ""
                    } catch (_: SecurityException) {
                        ""
                    }
                }
                val hasZungaName = deviceName.contains("Zunga", ignoreCase = true)
                if (!hasServiceUuid && !hasZungaName) return

                discoveredDevices[device.address] = device
                connectToDevice(device, device.address)
            }

            override fun onScanFailed(errorCode: Int) {
                Log.e(tag, "[BluetoothMesh] Scan BLE falhou: $errorCode")
            }
        }
        scanCallback = callback
        scanJob?.cancel()
        scanJob = scope.launch(Dispatchers.IO) {
            while (isActive && running) {
                try {
                    scanner.startScan(null, settings, callback)
                } catch (e: SecurityException) {
                    Log.w(tag, "Permissão em falta para o scan BLE", e)
                    return@launch
                } catch (e: Exception) {
                    Log.w(tag, "Erro ao iniciar scan BLE: ${e.message}")
                }
                delay(SCAN_WINDOW_MS)
                try {
                    scanner.stopScan(callback)
                } catch (_: Exception) {
                }
                delay(SCAN_PAUSE_MS)
            }
        }
    }

    private fun checkBondedDevices(bluetoothAdapter: BluetoothAdapter) {
        val bonded = try {
            bluetoothAdapter.bondedDevices.orEmpty()
        } catch (e: SecurityException) {
            Log.w(tag, "Sem permissão para listar dispositivos emparelhados", e)
            emptySet()
        }
        bonded.forEach { device ->
            val name = try {
                device.name ?: ""
            } catch (e: SecurityException) {
                ""
            }
            if (name.contains("Zunga", ignoreCase = true)) {
                discoveredDevices[device.address] = device
                connectToDevice(device, device.address)
            }
        }
    }

    private fun startPeriodicRetry() {
        periodicRetryJob?.cancel()
        periodicRetryJob = scope.launch(Dispatchers.IO) {
            while (isActive && running) {
                delay(RETRY_INTERVAL_MS)
                if (!running) break
                discoveredDevices.values.forEach { device ->
                    connectToDevice(device, device.address)
                }
            }
        }
    }

    private fun closeSocket(socket: java.io.Closeable?) {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val RETRY_COOLDOWN_MS = 10_000L
        private const val RETRY_INTERVAL_MS = 15_000L
        private const val CONNECT_TIMEOUT_MS = 12_000L
        private const val SCAN_WINDOW_MS = 10_000L
        private const val SCAN_PAUSE_MS = 15_000L
    }
}
