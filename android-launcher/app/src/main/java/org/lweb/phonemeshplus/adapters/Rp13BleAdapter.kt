package org.lweb.phonemeshplus.adapters

import android.Manifest
import android.annotation.SuppressLint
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
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * BLE GATT transport for the existing RP13 + optional MNP bridge-byte wire form.
 * RP13 semantics, admission and routing remain owned by the LWeb runtime.
 */
class Rp13BleAdapter(
    private val context: Context,
    private val store: MeshSqliteStore,
    private val ingress: Rp13TransportIngress
) {
    companion object {
        const val TRANSPORT_NAME = "ble"
        val SERVICE_UUID: UUID = UUID.fromString("7A4B0001-8C9E-4D12-B3A1-9F8E7D6C5B4A")
        val CHAR_FRAME_UUID: UUID = UUID.fromString("7A4B0002-8C9E-4D12-B3A1-9F8E7D6C5B4A")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val running = AtomicBoolean(false)
    val isRunning: Boolean get() = running.get()

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var advSetCallback: AdvertisingSetCallback? = null
    private var scanCallback: ScanCallback? = null
    private val globalInFlight = AtomicReference<MeshSqliteStore.QueuedFrame?>(null)
    private val subscribedDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val activeClients = ConcurrentHashMap<String, BluetoothGatt>()
    private val connectingClients = ConcurrentHashMap.newKeySet<String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val retryScheduled = AtomicBoolean(false)
    private val retryTask = Runnable {
        retryScheduled.set(false)
        drainNext()
    }

    fun hasBlePermissions(): Boolean {
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return permissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (!hasBlePermissions()) return false
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: return false
        val adapter = manager.adapter ?: return false
        if (!adapter.isEnabled) return false
        if (!running.compareAndSet(false, true)) return isRunning

        return try {
            if (!openGattServer(manager) || !startAdvertiser(adapter) || !startScanner(adapter)) {
                stop()
                false
            } else {
                true
            }
        } catch (_: SecurityException) {
            stop()
            false
        } catch (_: IllegalStateException) {
            stop()
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        cleanupRadioResources()
    }

    @SuppressLint("MissingPermission")
    private fun openGattServer(manager: BluetoothManager): Boolean {
        val server = manager.openGattServer(context, gattServerCallback) ?: return false
        gattServer = server
        val service = BluetoothGattService(
            SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )
        val characteristic = BluetoothGattCharacteristic(
            CHAR_FRAME_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_READ or
                BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        characteristic.addDescriptor(
            BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or
                    BluetoothGattDescriptor.PERMISSION_WRITE
            )
        )
        service.addCharacteristic(characteristic)
        return server.addService(service)
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            val validTarget = descriptor.uuid == CCCD_UUID
            val enabled = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            val disabled = value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
            if (preparedWrite || offset != 0 || !validTarget || (!enabled && !disabled)) {
                if (responseNeeded) {
                    gattServer?.sendResponse(
                        device, requestId,
                        if (offset != 0) BluetoothGatt.GATT_INVALID_OFFSET else BluetoothGatt.GATT_FAILURE,
                        0, null
                    )
                }
                return
            }
            if (enabled) subscribedDevices[device.address] = device
            else subscribedDevices.remove(device.address)
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            if (enabled) drainNext()
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (preparedWrite || offset != 0) {
                if (responseNeeded) {
                    gattServer?.sendResponse(
                        device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, 0, null
                    )
                }
                return
            }
            if (characteristic.uuid != CHAR_FRAME_UUID ||
                !Rp13MnpContract.isValidWireFrame(value)
            ) {
                if (responseNeeded) {
                    gattServer?.sendResponse(
                        device, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, 0, null
                    )
                }
                return
            }
            val accepted = try {
                ingress.receive(value.copyOf(), TRANSPORT_NAME, device.address, null)
                true
            } catch (_: IllegalArgumentException) {
                false
            } catch (_: IllegalStateException) {
                false
            }
            if (responseNeeded) {
                gattServer?.sendResponse(
                    device, requestId,
                    if (accepted) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE,
                    0, null
                )
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            val current = globalInFlight.get() ?: return
            if (current.peerId != device.address ||
                !globalInFlight.compareAndSet(current, null)
            ) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                store.removeQueued(current.id)
                drainNext()
            } else {
                scheduleSingleRetry()
            }
        }

        override fun onConnectionStateChange(
            device: BluetoothDevice,
            status: Int,
            newState: Int
        ) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                subscribedDevices.remove(device.address)
                val current = globalInFlight.get()
                if (current?.peerId == device.address &&
                    globalInFlight.compareAndSet(current, null)
                ) {
                    scheduleSingleRetry()
                }
            }
        }
    }

    private fun scheduleSingleRetry(delayMs: Long = 250L) {
        if (running.get() && retryScheduled.compareAndSet(false, true)) {
            mainHandler.postDelayed(retryTask, delayMs)
        }
    }

    @SuppressLint("MissingPermission")
    fun drainNext() {
        if (!running.get() || subscribedDevices.isEmpty()) return
        val next = store.nextQueued(TRANSPORT_NAME, 64)
            .firstOrNull { subscribedDevices.containsKey(it.peerId) } ?: return
        if (!globalInFlight.compareAndSet(null, next)) return

        val target = subscribedDevices[next.peerId]
        val characteristic = gattServer
            ?.getService(SERVICE_UUID)
            ?.getCharacteristic(CHAR_FRAME_UUID)
        if (target == null || characteristic == null) {
            globalInFlight.compareAndSet(next, null)
            scheduleSingleRetry()
            return
        }

        val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gattServer?.notifyCharacteristicChanged(
                target, characteristic, false, next.frame
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = next.frame
            @Suppress("DEPRECATION")
            gattServer?.notifyCharacteristicChanged(target, characteristic, false) == true
        }
        if (!accepted && globalInFlight.compareAndSet(next, null)) {
            scheduleSingleRetry()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertiser(adapter: BluetoothAdapter): Boolean {
        val bleAdvertiser = adapter.bluetoothLeAdvertiser ?: return false
        advertiser = bleAdvertiser
        val codedPhy = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            adapter.isLeCodedPhySupported
        val parameters = AdvertisingSetParameters.Builder()
            .setLegacyMode(!codedPhy)
            .setConnectable(true)
            .setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
            .apply {
                if (codedPhy) {
                    setPrimaryPhy(BluetoothDevice.PHY_LE_CODED)
                    setSecondaryPhy(BluetoothDevice.PHY_LE_CODED)
                }
            }
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val callback = object : AdvertisingSetCallback() {}
        advSetCallback = callback
        bleAdvertiser.startAdvertisingSet(parameters, data, null, null, null, callback)
        return true
    }

    @SuppressLint("MissingPermission")
    private fun startScanner(adapter: BluetoothAdapter): Boolean {
        val bleScanner = adapter.bluetoothLeScanner ?: return false
        scanner = bleScanner
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val codedPhy = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            adapter.isLeCodedPhySupported
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .apply {
                if (codedPhy) {
                    setLegacy(false)
                    setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
                }
            }
            .build()
        val callback = object : ScanCallback() {
            @SuppressLint("MissingPermission")
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device
                if (!running.get() || activeClients.containsKey(device.address) ||
                    !connectingClients.add(device.address)
                ) return
                val gatt = try {
                    if (codedPhy) {
                        device.connectGatt(
                            context, false, gattClientCallback,
                            BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_CODED
                        )
                    } else {
                        device.connectGatt(
                            context, false, gattClientCallback, BluetoothDevice.TRANSPORT_LE
                        )
                    }
                } catch (_: SecurityException) {
                    null
                }
                if (gatt == null) connectingClients.remove(device.address)
                else activeClients[device.address] = gatt
            }

            override fun onScanFailed(errorCode: Int) {
                if (running.get()) scheduleSingleRetry(1_000L)
            }
        }
        scanCallback = callback
        bleScanner.startScan(listOf(filter), settings, callback)
        return true
    }

    private val gattClientCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(
            gatt: BluetoothGatt,
            status: Int,
            newState: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS &&
                newState == BluetoothProfile.STATE_CONNECTED
            ) {
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectingClients.remove(gatt.device.address)
                activeClients.remove(gatt.device.address, gatt)
                gatt.close()
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                gatt.disconnect()
                return
            }
            val characteristic = gatt.getService(SERVICE_UUID)
                ?.getCharacteristic(CHAR_FRAME_UUID) ?: return
            val descriptor = characteristic.getDescriptor(CCCD_UUID) ?: return
            if (!gatt.setCharacteristicNotification(characteristic, true)) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(
                    descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                )
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            receiveClientFrame(gatt, characteristic, value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            receiveClientFrame(gatt, characteristic, value)
        }
    }

    private fun receiveClientFrame(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ) {
        if (characteristic.uuid != CHAR_FRAME_UUID ||
            !Rp13MnpContract.isValidWireFrame(value)
        ) return
        try {
            ingress.receive(
                value.copyOf(), TRANSPORT_NAME, gatt.device.address, null
            )
        } catch (_: IllegalArgumentException) {
            // Malformed bridge metadata is rejected at the transport boundary.
        } catch (_: IllegalStateException) {
            // Keep a malformed peer frame from terminating the GATT callback.
        }
    }

    @SuppressLint("MissingPermission")
    private fun cleanupRadioResources() {
        mainHandler.removeCallbacks(retryTask)
        retryScheduled.set(false)
        globalInFlight.set(null)
        subscribedDevices.clear()
        scanCallback?.let { scanner?.stopScan(it) }
        scanCallback = null
        advSetCallback?.let { advertiser?.stopAdvertisingSet(it) }
        advSetCallback = null
        activeClients.values.forEach { client ->
            runCatching { client.disconnect() }
            runCatching { client.close() }
        }
        activeClients.clear()
        connectingClients.clear()
        gattServer?.close()
        gattServer = null
        scanner = null
        advertiser = null
    }
}
