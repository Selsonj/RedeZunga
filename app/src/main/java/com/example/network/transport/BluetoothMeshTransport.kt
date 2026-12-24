package com.example.network.transport

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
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
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * BLE GATT transport for Rede Zunga v1.
 *
 * - BLE advertising/scanning discovers nearby Zunga devices using a private
 *   128-bit service UUID.
 * - Data travels over GATT: the connecting side (central/client) writes chunks
 *   to the peer's characteristic; the accepting side (peripheral/server) sends
 *   chunks back through characteristic notifications.
 * - No Bluetooth Classic/RFCOMM, no pairing and no classic MAC lookup is needed.
 * - Every connection carries a newline-delimited JSON handshake followed by
 *   mesh packets. A node keeps one logical link per remote node ID; when both
 *   sides connect simultaneously the link initiated by the lower node ID wins.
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

    private class GattLink(
        val address: String,
        val device: BluetoothDevice,
        val isInitiator: Boolean
    ) {
        @Volatile
        var gatt: BluetoothGatt? = null
        var nodeId: String? = null
        var peerName: String = ""
        var peerDeviceModel: String = ""
        var peerLocation: String = ""
        var peerPublicKey: String = ""
        var handshakeComplete: Boolean = false
        var remoteHandshakeReceived: Boolean = false
        var closed: Boolean = false
        var mtu: Int = DEFAULT_MTU
        var discoveryStarted: Boolean = false
        var localReady: Boolean = false
        var outInFlight: Boolean = false
        var outFailures: Int = 0
        var clientCharacteristic: BluetoothGattCharacteristic? = null
        val receiveBuffer = ByteArrayOutputStream()
        val outQueue = ArrayDeque<ByteArray>()
    }

    private val bluetoothManager: BluetoothManager? by lazy {
        context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    }

    private val localInitiatorKey: ByteArray by lazy {
        MessageDigest.getInstance("SHA-256")
            .digest(myNodeIdProvider().toByteArray(Charsets.UTF_8))
            .copyOf(INITIATOR_KEY_BYTES)
    }

    private val lock = Any()
    private val serverNotifyLock = Any()

    // Node ID -> accepted link after handshake.
    private val registeredLinks = HashMap<String, GattLink>()
    // Raw GATT links before/after handshake, keyed by the BLE device address.
    private val clientLinks = ConcurrentHashMap<String, GattLink>()
    private val serverLinks = ConcurrentHashMap<String, GattLink>()

    private val discoveredDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val connectingAddresses = ConcurrentHashMap.newKeySet<String>()
    private val lastAttemptAt = ConcurrentHashMap<String, Long>()

    @Volatile
    private var running = false
    private var gattServer: BluetoothGattServer? = null
    private var serverCharacteristic: BluetoothGattCharacteristic? = null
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
            if (!startGattServer()) {
                Log.e(tag, "Não foi possível criar o servidor GATT")
                stop()
                onStateChanged("GATT_SERVER_FAILED")
                return false
            }
            startBleScanning(bluetoothAdapter)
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

        val links = (clientLinks.values + serverLinks.values).distinct()
        links.forEach { closeLink(it) }
        clientLinks.clear()
        serverLinks.clear()
        synchronized(lock) {
            registeredLinks.clear()
        }
        try {
            gattServer?.close()
        } catch (_: Exception) {
        }
        gattServer = null
        serverCharacteristic = null
        discoveredDevices.clear()
        connectingAddresses.clear()
        lastAttemptAt.clear()
        onStateChanged("STOPPED")
    }

    override fun sendToAll(payload: String, excludePeerIds: Set<String>): Int {
        val snapshot = synchronized(lock) { registeredLinks.values.toList() }
        var sent = 0
        snapshot.forEach { link ->
            val nodeId = link.nodeId
            if (nodeId != null && nodeId !in excludePeerIds) {
                if (enqueueFrame(link, payload)) sent++
            }
        }
        return sent
    }

    override fun disconnect(nodeId: String) {
        val link = synchronized(lock) { registeredLinks[nodeId] }
        if (link != null) closeLink(link)
    }

    // ---------------------------------------------------------------------
    // GATT server (peripheral)
    // ---------------------------------------------------------------------

    private fun startGattServer(): Boolean {
        val manager = bluetoothManager ?: return false
        val server = try {
            manager.openGattServer(context, serverCallback)
        } catch (e: SecurityException) {
            Log.w(tag, "Sem permissão para abrir servidor GATT", e)
            null
        }
        if (server == null) return false

        val service = BluetoothGattService(serviceUuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val characteristic = BluetoothGattCharacteristic(
            characteristicUuid,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val cccd = BluetoothGattDescriptor(
            cccdUuid,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
        characteristic.addDescriptor(cccd)
        service.addCharacteristic(characteristic)

        val added = try {
            server.addService(service)
        } catch (e: SecurityException) {
            Log.w(tag, "Sem permissão para adicionar serviço GATT", e)
            false
        }
        if (!added) {
            try {
                server.close()
            } catch (_: Exception) {
            }
            return false
        }
        gattServer = server
        serverCharacteristic = characteristic
        return true
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (!running) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(tag, "[BluetoothMesh] Serviço GATT adicionado; a iniciar anúncio")
                startBleAdvertising()
            } else {
                Log.e(tag, "[BluetoothMesh] Falha ao adicionar serviço GATT: $status")
                onStateChanged("GATT_SERVICE_FAILED")
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            val address = device.address
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                val link = GattLink(address, device, isInitiator = false)
                serverLinks[address] = link
                Log.d(tag, "[BluetoothMesh] Ligação GATT recebida de $address")
                // If the peer never completes the handshake, free the slot.
                scope.launch {
                    delay(CONNECT_TIMEOUT_MS * 2)
                    if (!link.closed && !link.handshakeComplete) closeLink(link)
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                serverLinks[address]?.let { closeLink(it) }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            serverLinks[device.address]?.let { link ->
                synchronized(link) { link.mtu = mtu }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            val link = serverLinks[device.address]
            if (descriptor.uuid != cccdUuid || link == null) {
                if (responseNeeded) {
                    try {
                        gattServer?.sendResponse(
                            device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, value
                        )
                    } catch (_: Exception) {
                    }
                }
                return
            }
            if (responseNeeded) {
                try {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                } catch (_: Exception) {
                }
            }
            // Notifications are now enabled by the central; start the handshake.
            markLocalReadyAndStartHandshake(link)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            val link = serverLinks[device.address]
            if (characteristic.uuid == characteristicUuid && link != null) {
                handleIncomingBytes(link, value)
            }
            if (responseNeeded) {
                try {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                } catch (_: Exception) {
                }
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            val link = serverLinks[device.address] ?: return
            synchronized(link) { link.outInFlight = false }
            if (status == BluetoothGatt.GATT_SUCCESS) {
                pumpLink(link)
            } else {
                Log.w(tag, "[BluetoothMesh] Notificação GATT falhou para ${device.address}: $status")
                closeLink(link)
            }
        }
    }

    private fun startBleAdvertising() {
        if (!running || advertiseCallback != null) return
        val bluetoothAdapter = adapter() ?: return
        val advertiser = bluetoothAdapter.bluetoothLeAdvertiser ?: run {
            Log.w(tag, "[BluetoothMesh] Sem suporte para anúncio BLE")
            return
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        // Primary packet: private service UUID (128-bit) + 4-byte initiator key
        // in manufacturer data. This fits the 31-byte legacy advertisement and
        // gives both sides a deterministic rule for who opens the GATT link.
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(serviceUuid))
            .addManufacturerData(MANUFACTURER_ID, localInitiatorKey)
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
            advertiser.startAdvertising(settings, data, callback)
        } catch (e: SecurityException) {
            Log.w(tag, "Permissão em falta para anunciar por BLE", e)
            advertiseCallback = null
        }
    }

    // ---------------------------------------------------------------------
    // GATT client (central) and discovery
    // ---------------------------------------------------------------------

    private fun startBleScanning(bluetoothAdapter: BluetoothAdapter) {
        val scanner = bluetoothAdapter.bluetoothLeScanner ?: run {
            Log.w(tag, "[BluetoothMesh] Sem suporte para scan BLE")
            return
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (!running) return
                val device = result.device ?: return
                val record = result.scanRecord
                val hasServiceUuid = record?.serviceUuids.orEmpty().contains(ParcelUuid(serviceUuid))
                // Only devices advertising the Rede Zunga service are candidates.
                if (!hasServiceUuid) return
                val remoteKey = record?.getManufacturerSpecificData(MANUFACTURER_ID) ?: return
                if (remoteKey.size < INITIATOR_KEY_BYTES) return
                // Lower key initiates, higher key waits as GATT server. Both
                // sides compute the same comparison, so only one link is created.
                if (!shouldInitiate(remoteKey)) return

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

    private fun shouldInitiate(remoteKey: ByteArray): Boolean {
        val mine = localInitiatorKey
        for (index in 0 until INITIATOR_KEY_BYTES) {
            val a = mine[index].toInt() and 0xFF
            val b = remoteKey[index].toInt() and 0xFF
            if (a != b) return a < b
        }
        return false
    }

    private fun connectToDevice(device: BluetoothDevice, address: String) {
        if (!running) return
        if (connectingAddresses.contains(address)) return
        clientLinks[address]?.let { if (!it.closed) return }
        val now = System.currentTimeMillis()
        if (now - (lastAttemptAt[address] ?: 0L) < RETRY_COOLDOWN_MS) return
        connectingAddresses.add(address)
        lastAttemptAt[address] = now

        val link = GattLink(address, device, isInitiator = true)
        clientLinks[address] = link
        val gatt = try {
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            Log.w(tag, "Permissão em falta ao ligar GATT a $address", e)
            null
        } catch (e: Exception) {
            Log.w(tag, "Erro ao ligar GATT a $address", e)
            null
        }
        if (gatt == null) {
            clientLinks.remove(address, link)
            connectingAddresses.remove(address)
            return
        }
        synchronized(link) { link.gatt = gatt }
        scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (!link.closed && !link.handshakeComplete) closeLink(link)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val address = gatt.device.address
            val link = clientLinks[address] ?: return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                synchronized(link) { link.gatt = gatt }
                try {
                    gatt.requestMtu(TARGET_MTU)
                } catch (_: Exception) {
                }
                startServiceDiscovery(link)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                closeLink(link)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            val link = clientLinks[gatt.device.address] ?: return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                synchronized(link) { link.mtu = mtu }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val link = clientLinks[gatt.device.address] ?: return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(tag, "[BluetoothMesh] Descoberta de serviços falhou: $status")
                closeLink(link)
                return
            }
            val characteristic = gatt.getService(serviceUuid)?.getCharacteristic(characteristicUuid)
            if (characteristic == null) {
                Log.w(tag, "[BluetoothMesh] Serviço/característica Zunga não encontrados")
                closeLink(link)
                return
            }
            link.clientCharacteristic = characteristic
            val notificationsEnabled = try {
                gatt.setCharacteristicNotification(characteristic, true)
            } catch (e: Exception) {
                false
            }
            if (!notificationsEnabled) {
                closeLink(link)
                return
            }
            val cccd = characteristic.getDescriptor(cccdUuid)
            if (cccd == null) {
                closeLink(link)
                return
            }
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            val writeStarted = try {
                gatt.writeDescriptor(cccd)
            } catch (e: Exception) {
                false
            }
            if (!writeStarted) closeLink(link)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val link = clientLinks[gatt.device.address] ?: return
            if (descriptor.uuid != cccdUuid) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                markLocalReadyAndStartHandshake(link)
            } else {
                Log.w(tag, "[BluetoothMesh] Falha ao activar notificações GATT: $status")
                closeLink(link)
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            val link = clientLinks[gatt.device.address] ?: return
            synchronized(link) { link.outInFlight = false }
            if (status == BluetoothGatt.GATT_SUCCESS) {
                pumpLink(link)
            } else {
                Log.w(tag, "[BluetoothMesh] Escrita GATT falhou para ${gatt.device.address}: $status")
                closeLink(link)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            handleClientNotification(gatt, characteristic.value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleClientNotification(gatt, value)
        }
    }

    private fun handleClientNotification(gatt: BluetoothGatt, value: ByteArray?) {
        if (value == null) return
        val link = clientLinks[gatt.device.address] ?: return
        handleIncomingBytes(link, value)
    }

    private fun startServiceDiscovery(link: GattLink) {
        val shouldStart = synchronized(link) {
            if (link.closed || link.discoveryStarted) false else {
                link.discoveryStarted = true
                true
            }
        }
        if (!shouldStart) return
        val started = try {
            link.gatt?.discoverServices() == true
        } catch (e: Exception) {
            false
        }
        if (!started) closeLink(link)
    }

    // ---------------------------------------------------------------------
    // Link handshake, framing and queues
    // ---------------------------------------------------------------------

    private fun markLocalReadyAndStartHandshake(link: GattLink) {
        val shouldStart = synchronized(link) {
            if (link.closed || link.localReady) false else {
                link.localReady = true
                true
            }
        }
        if (!shouldStart) return
        enqueueFrame(link, handshakeJson())
        tryFinishHandshake(link)
    }

    private fun handshakeJson(): String = JSONObject().apply {
        put("type", "HANDSHAKE")
        put("protocol", "zunga-v1")
        put("nodeId", myNodeIdProvider())
        put("name", myNodeNameProvider())
        put("deviceModel", Build.MODEL)
        put("location", myLocationProvider())
        put("publicKey", myPublicKeyProvider())
    }.toString()

    private fun enqueueFrame(link: GattLink, payload: String): Boolean {
        val bytes = (payload + "\n").toByteArray(Charsets.UTF_8)
        val enqueued = synchronized(link) {
            if (link.closed) return false
            val maxChunk = (link.mtu - ATT_OVERHEAD).coerceAtLeast(MIN_CHUNK)
            var index = 0
            while (index < bytes.size) {
                val end = minOf(index + maxChunk, bytes.size)
                link.outQueue.addLast(bytes.copyOfRange(index, end))
                index = end
            }
            true
        }
        if (enqueued) pumpLink(link)
        return enqueued
    }

    private fun pumpLink(link: GattLink) {
        if (link.closed) return
        val chunk: ByteArray = synchronized(link) {
            if (link.closed || link.outInFlight || !link.localReady) return
            val next = link.outQueue.pollFirst() ?: return
            link.outInFlight = true
            next
        }

        val started: Boolean = if (link.isInitiator) {
            val gatt = link.gatt
            val characteristic = link.clientCharacteristic
            if (gatt != null && characteristic != null) {
                try {
                    characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    characteristic.value = chunk
                    gatt.writeCharacteristic(characteristic)
                } catch (e: Exception) {
                    Log.w(tag, "Erro writeCharacteristic", e)
                    false
                }
            } else {
                false
            }
        } else {
            val server = gattServer
            val characteristic = serverCharacteristic
            if (server != null && characteristic != null) {
                try {
                    synchronized(serverNotifyLock) {
                        characteristic.value = chunk
                        server.notifyCharacteristicChanged(link.device, characteristic, false)
                    }
                } catch (e: Exception) {
                    Log.w(tag, "Erro notifyCharacteristicChanged", e)
                    false
                }
            } else {
                false
            }
        }

        if (!started) {
            var shouldClose = false
            synchronized(link) {
                link.outInFlight = false
                link.outFailures += 1
                if (link.outFailures >= MAX_SEND_RETRIES) {
                    shouldClose = true
                } else if (!link.closed) {
                    link.outQueue.addFirst(chunk)
                }
            }
            if (shouldClose) {
                Log.w(tag, "[BluetoothMesh] Envio GATT falhou repetidamente para ${link.address}")
                closeLink(link)
            } else {
                scope.launch {
                    delay(SEND_RETRY_DELAY_MS)
                    pumpLink(link)
                }
            }
        } else {
            synchronized(link) { link.outFailures = 0 }
        }
    }

    private fun handleIncomingBytes(link: GattLink, bytes: ByteArray) {
        if (bytes.isEmpty() || link.closed) return
        val lines = synchronized(link) {
            if (link.closed) return
            if (link.receiveBuffer.size() + bytes.size > MAX_BUFFER_BYTES) {
                link.receiveBuffer.reset()
                return@synchronized emptyList()
            }
            link.receiveBuffer.write(bytes)
            val buffer = link.receiveBuffer.toByteArray()
            val extracted = ArrayList<String>()
            var start = 0
            for (index in buffer.indices) {
                if (buffer[index] == NEWLINE) {
                    if (index > start) extracted.add(String(buffer, start, index - start, Charsets.UTF_8))
                    start = index + 1
                }
            }
            if (start > 0) {
                link.receiveBuffer.reset()
                if (start < buffer.size) link.receiveBuffer.write(buffer, start, buffer.size - start)
            }
            extracted
        }
        lines.forEach { line ->
            if (!link.handshakeComplete) {
                handleHandshakeLine(link, line)
                if (link.closed) return
            } else {
                val nodeId = link.nodeId ?: return@forEach
                onPacketReceived(nodeId, line)
            }
        }
    }

    private fun handleHandshakeLine(link: GattLink, line: String) {
        val handshake = try {
            JSONObject(line)
        } catch (e: Exception) {
            closeLink(link)
            return
        }
        if (handshake.optString("type") != "HANDSHAKE") {
            closeLink(link)
            return
        }
        val remoteNodeId = handshake.optString("nodeId")
        val remoteName = handshake.optString("name").ifBlank { "Zunga BT Node" }
        val remotePublicKey = handshake.optString("publicKey")
        if (remoteNodeId.isBlank() || remotePublicKey.isBlank() || remoteNodeId == myNodeIdProvider()) {
            closeLink(link)
            return
        }

        synchronized(link) {
            if (link.closed || link.handshakeComplete) return
            link.nodeId = remoteNodeId
            link.peerName = remoteName
            link.peerDeviceModel = handshake.optString("deviceModel", "Bluetooth Mesh Node")
            link.peerLocation = handshake.optString("location", "Alcance Bluetooth")
            link.peerPublicKey = remotePublicKey
            link.remoteHandshakeReceived = true
        }
        // Do not complete the handshake until our own handshake frame is queued.
        tryFinishHandshake(link)
    }

    private fun tryFinishHandshake(link: GattLink) {
        val ready = synchronized(link) {
            if (link.closed || link.handshakeComplete || !link.localReady || !link.remoteHandshakeReceived) {
                return
            }
            link.handshakeComplete = true
            true
        }
        if (!ready) return

        val remoteNodeId = link.nodeId ?: return
        val remoteName = link.peerName
        var accepted = false
        var replaced: GattLink? = null
        val peer: TransportPeer
        synchronized(lock) {
            val existing = registeredLinks[remoteNodeId]
            if (existing == null || existing === link) {
                registeredLinks[remoteNodeId] = link
                accepted = true
            } else {
                val lowerNodeInitiates = myNodeIdProvider().compareTo(remoteNodeId) < 0
                val keepNew = lowerNodeInitiates == link.isInitiator
                if (keepNew) {
                    registeredLinks[remoteNodeId] = link
                    replaced = existing
                    accepted = true
                }
            }
            peer = TransportPeer(
                nodeId = remoteNodeId,
                name = remoteName,
                deviceModel = link.peerDeviceModel,
                location = link.peerLocation,
                publicKey = link.peerPublicKey
            )
        }
        if (!accepted) {
            closeLink(link)
            return
        }
        replaced?.let { closeLink(it) }
        onPeerConnected(peer)
    }

    private fun closeLink(link: GattLink) {
        var removedNodeId: String? = null
        synchronized(lock) {
            if (link.closed) return
            link.closed = true
            val nodeId = link.nodeId
            if (nodeId != null && registeredLinks[nodeId] === link) {
                registeredLinks.remove(nodeId)
                removedNodeId = nodeId
            }
        }
        clientLinks.remove(link.address, link)
        serverLinks.remove(link.address, link)
        connectingAddresses.remove(link.address)
        lastAttemptAt[link.address] = System.currentTimeMillis()
        try {
            link.gatt?.disconnect()
            link.gatt?.close()
        } catch (_: Exception) {
        }
        if (!link.isInitiator) {
            try {
                gattServer?.cancelConnection(link.device)
            } catch (_: Exception) {
            }
        }
        removedNodeId?.let { onPeerDisconnected(it) }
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

    companion object {
        // Custom 128-bit UUIDs. Do NOT use 0xFE9F/0xFE2C: those are Google
        // assigned UUIDs and make Nearby/Fast Pair services treat the phone as a
        // Google accessory, triggering unwanted pairing prompts.
        const val SERVICE_UUID = "4be2a1e4-da4e-43cc-8052-036c1876c88d"
        const val CHARACTERISTIC_UUID = "4be2a1e4-da4e-43cc-8052-036c1876c88e"
        const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

        private val serviceUuid = UUID.fromString(SERVICE_UUID)
        private val characteristicUuid = UUID.fromString(CHARACTERISTIC_UUID)
        private val cccdUuid = UUID.fromString(CCCD_UUID)

        private const val DEFAULT_MTU = 23
        private const val TARGET_MTU = 512
        private const val ATT_OVERHEAD = 3
        private const val MIN_CHUNK = 20
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val RETRY_COOLDOWN_MS = 10_000L
        private const val RETRY_INTERVAL_MS = 15_000L
        private const val SCAN_WINDOW_MS = 10_000L
        private const val SCAN_PAUSE_MS = 15_000L
        private const val SEND_RETRY_DELAY_MS = 80L
        private const val MAX_SEND_RETRIES = 3
        private const val MAX_BUFFER_BYTES = 256 * 1024
        private const val NEWLINE = '\n'.code.toByte()
        private const val MANUFACTURER_ID = 0xFFFF
        private const val INITIATOR_KEY_BYTES = 4
    }
}
