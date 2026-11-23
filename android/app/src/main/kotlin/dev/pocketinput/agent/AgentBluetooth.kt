package dev.pocketinput.agent

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@SuppressLint("MissingPermission")
internal class AgentRfcomm(
    private val adapter: BluetoothAdapter,
    private val connect: (AgentChannel) -> Unit,
    private val failed: () -> Unit,
) : Closeable {
    private val closed = AtomicBoolean()
    @Volatile private var socket: BluetoothServerSocket? = null

    fun start() {
        Thread(::listen, "PocketInput RFCOMM listener").apply { isDaemon = true }.start()
    }

    private fun listen() {
        try {
            val listener = adapter.listenUsingRfcommWithServiceRecord("Pocket Input", AgentWire.service)
            socket = listener
            if (closed.get()) {
                listener.close()
                return
            }
            while (!closed.get()) {
                val peer = listener.accept()
                if (closed.get() || peer.remoteDevice.bondState != BluetoothDevice.BOND_BONDED) {
                    peer.close()
                    continue
                }
                try {
                    connect(RfcommChannel(peer))
                } catch (_: Exception) {
                    runCatching { peer.close() }
                }
            }
        } catch (_: IOException) {
            if (!closed.get()) failed()
        } catch (_: SecurityException) {
            if (!closed.get()) failed()
        }
    }

    override fun close() {
        closed.set(true)
        runCatching { socket?.close() }
    }

    private class RfcommChannel(private val socket: BluetoothSocket) : AgentChannel {
        override val input = socket.inputStream
        override val address = socket.remoteDevice.address
        override val peer = socket.remoteDevice.name?.takeIf(String::isNotBlank) ?: address
        override val medium = AgentWire.RFCOMM
        override fun write(data: ByteArray) = socket.outputStream.write(data)
        override fun close() = socket.close()
    }
}

@SuppressLint("MissingPermission", "NewApi")
internal class AgentBle(
    private val context: Context,
    private val manager: BluetoothManager,
    private val connect: (AgentChannel) -> Unit,
    private val failed: () -> Unit,
) : Closeable {
    private val lock = Any()
    private val closed = AtomicBoolean()
    private val advertiser = manager.adapter?.bluetoothLeAdvertiser
    private var server: BluetoothGattServer? = null
    private var connection: BleChannel? = null
    private val transmit = BluetoothGattCharacteristic(
        AgentWire.tx, BluetoothGattCharacteristic.PROPERTY_NOTIFY,
        BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED_MITM,
    ).apply {
        addDescriptor(BluetoothGattDescriptor(
            AgentWire.cccd, BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED_MITM,
        ))
    }
    private val receive = BluetoothGattCharacteristic(
        AgentWire.rx, BluetoothGattCharacteristic.PROPERTY_WRITE,
        BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED_MITM,
    )
    private val advertisingCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            if (!closed.get()) failed()
        }
    }
    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (closed.get()) return
            if (status != BluetoothGatt.GATT_SUCCESS || service.uuid != AgentWire.service) {
                failed()
                return
            }
            val settings = AdvertiseSettings.Builder()
                .setConnectable(true)
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .build()
            val data = AdvertiseData.Builder().addServiceUuid(ParcelUuid(AgentWire.service)).build()
            try {
                advertiser?.startAdvertising(settings, data, advertisingCallback)
            } catch (_: SecurityException) {
                failed()
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                synchronized(lock) { connection?.takeIf { it.address == device.address } }?.close()
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            val valid = descriptor.uuid == AgentWire.cccd && descriptor.characteristic.uuid == AgentWire.tx &&
                !preparedWrite && offset == 0 && device.bondState == BluetoothDevice.BOND_BONDED
            val subscribe = valid && value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            val unsubscribe = valid && value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
            val gatt = synchronized(lock) { server } ?: return
            var created: BleChannel? = null
            var retired: BleChannel? = null
            val allowed = synchronized(lock) {
                val current = connection
                if (closed.get() || (!subscribe && !unsubscribe) ||
                    (current != null && current.address != device.address)
                ) false else {
                    if (subscribe && current == null) {
                        created = BleChannel(gatt, device)
                        connection = created
                    }
                    if (unsubscribe) retired = current
                    true
                }
            }
            if (responseNeeded) {
                gatt.sendResponse(device, requestId, response(allowed), 0, null)
            }
            retired?.close()
            created?.let(connect)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            val current = synchronized(lock) { connection?.takeIf { it.address == device.address } }
            val valid = current != null && characteristic.uuid == AgentWire.rx && responseNeeded &&
                !preparedWrite && offset == 0 && value.size in 1..20 &&
                device.bondState == BluetoothDevice.BOND_BONDED
            if (responseNeeded) {
                val gatt = synchronized(lock) { server } ?: return
                // Confirm the write before permitting an authentication response notification.
                gatt.sendResponse(device, requestId, response(valid), 0, null)
            }
            if (!valid || current?.incoming?.offer(value.copyOf()) != true) current?.close()
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            synchronized(lock) { connection?.takeIf { it.address == device.address } }
                ?.notification?.offer(status == BluetoothGatt.GATT_SUCCESS)
        }
    }

    fun start(): Boolean {
        if (advertiser == null) return false
        return try {
            val gatt = manager.openGattServer(context, gattCallback) ?: return false
            synchronized(lock) { server = gatt }
            val service = BluetoothGattService(AgentWire.service, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            service.addCharacteristic(receive)
            service.addCharacteristic(transmit)
            gatt.addService(service)
        } catch (_: SecurityException) {
            false
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { advertiser?.stopAdvertising(advertisingCallback) }
        val old = synchronized(lock) { connection }
        old?.close()
        synchronized(lock) {
            runCatching { server?.close() }
            server = null
        }
    }

    private fun response(ok: Boolean) = if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE

    private inner class BleChannel(
        private val gatt: BluetoothGattServer,
        private val device: BluetoothDevice,
    ) : AgentChannel {
        private val ended = AtomicBoolean()
        val incoming = ArrayBlockingQueue<ByteArray>(32)
        val notification = ArrayBlockingQueue<Boolean>(1)
        override val address = device.address
        override val peer = device.name?.takeIf(String::isNotBlank) ?: address
        override val medium = AgentWire.BLE

        override val input: InputStream = object : InputStream() {
            private var buffer = ByteArray(0)
            private var offset = 0

            override fun read(): Int {
                val byte = ByteArray(1)
                return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 255
            }

            override fun read(target: ByteArray, start: Int, count: Int): Int {
                if (count == 0) return 0
                if (ended.get()) return -1
                if (offset == buffer.size) {
                    buffer = incoming.take()
                    offset = 0
                    if (buffer.isEmpty() || ended.get()) return -1
                }
                val size = minOf(count, buffer.size - offset)
                buffer.copyInto(target, start, offset, offset + size)
                offset += size
                return size
            }
        }

        @Suppress("DEPRECATION")
        override fun write(data: ByteArray) {
            for (offset in data.indices step 20) {
                if (ended.get()) throw IOException()
                val fragment = data.copyOfRange(offset, minOf(offset + 20, data.size))
                val sent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.notifyCharacteristicChanged(device, transmit, false, fragment) ==
                        BluetoothStatusCodes.SUCCESS
                } else {
                    transmit.value = fragment
                    gatt.notifyCharacteristicChanged(device, transmit, false)
                }
                if (!sent || notification.poll(2, TimeUnit.SECONDS) != true) throw IOException()
            }
        }

        override fun close() {
            if (!ended.compareAndSet(false, true)) return
            incoming.clear()
            incoming.offer(ByteArray(0))
            notification.offer(false)
            synchronized(lock) {
                if (connection === this) {
                    runCatching { gatt.cancelConnection(device) }
                    connection = null
                }
            }
        }
    }
}
