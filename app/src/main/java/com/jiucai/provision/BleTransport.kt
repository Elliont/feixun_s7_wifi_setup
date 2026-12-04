package com.jiucai.provision

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import java.util.UUID

data class BleDeviceInfo(val name: String, val address: String, val rssi: Int)

/** 一轮连接一个实例；GATT 操作串行，完成通知与业务通知分别等待。 */
@SuppressLint("MissingPermission") // 界面在调用前按 Android 版本检查 SCAN/CONNECT 与定位权限。
class BleTransport(private val context: Context, private val address: String) : BleLink, AutoCloseable {
    private data class Pending(val kind: String, val uuid: UUID?, val result: CompletableDeferred<Unit>)
    private val guard = Any()
    private var pending: Pending? = null
    @Volatile private var closed = false
    @Volatile private var failure: Exception? = null
    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private val codec = BleCodec(address)
    private val messages = (0..18).associateWith { Channel<BleCodec.Frame>(32) }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (closed) return
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) complete("connect", null, status)
            else if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED)
                fail(ProvisionException(20, "蓝牙连接断开，状态 $status"))
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = complete("services", null, status)
        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = complete("descriptor", descriptor.uuid, status)
        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = complete("write", characteristic.uuid, status)
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == NOTIFY) accept(value.copyOf())
        }
        @Deprecated("Android 12 及以前回调")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33 && characteristic.uuid == NOTIFY) accept(characteristic.value?.copyOf() ?: return)
        }
    }

    private fun accept(bytes: ByteArray) {
        if (closed) return
        val frame = codec.decode(bytes) ?: return
        val queue = messages[frame.opcode] ?: return
        if (queue.trySend(frame).isFailure && failure == null)
            fail(ProvisionException(19, "设备通知过多，请重新连接"))
    }

    private fun complete(kind: String, uuid: UUID?, status: Int) = synchronized(guard) {
        val waiting = pending
        if (!closed && waiting != null && waiting.kind == kind && waiting.uuid == uuid) {
            if (status == BluetoothGatt.GATT_SUCCESS) waiting.result.complete(Unit)
            else waiting.result.completeExceptionally(ProvisionException(19, "蓝牙操作失败，状态 $status"))
        }
        Unit
    }

    private fun fail(error: Exception) = synchronized(guard) {
        if (failure == null) {
            failure = error
            pending?.result?.completeExceptionally(error)
            messages.values.forEach { it.close(error) }
        }
    }

    private suspend fun operation(kind: String, uuid: UUID? = null, timeout: Long = 5_000, start: () -> Boolean) {
        val waiter = Pending(kind, uuid, CompletableDeferred())
        synchronized(guard) {
            failure?.let { throw it }
            check(!closed && pending == null)
            pending = waiter
        }
        try {
            if (!withContext(Dispatchers.Main.immediate) { start() }) throw ProvisionException(19, "无法启动蓝牙操作：$kind")
            if (withTimeoutOrNull(timeout) { waiter.result.await(); true } != true)
                throw ProvisionException(19, "蓝牙操作超时：$kind")
        } finally { synchronized(guard) { if (pending === waiter) pending = null } }
    }

    suspend fun connect() {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw ProvisionException(16, "此手机不支持蓝牙")
        if (!adapter.isEnabled) throw ProvisionException(16, "请先开启蓝牙")
        operation("connect", timeout = 10_000) {
            gatt = adapter.getRemoteDevice(address).connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            gatt != null
        }
        operation("services") { gatt!!.discoverServices() }
        val service = gatt!!.getService(SERVICE) ?: throw ProvisionException(18, "设备没有预期的配网服务")
        writeCharacteristic = service.getCharacteristic(WRITE) ?: throw ProvisionException(18, "设备缺少配网写入通道")
        val notify = service.getCharacteristic(NOTIFY) ?: throw ProvisionException(18, "设备缺少配网通知通道")
        val descriptor = notify.getDescriptor(CCCD) ?: throw ProvisionException(18, "设备不支持配网通知")
        operation("descriptor", CCCD) {
            if (!gatt!!.setCharacteristicNotification(notify, true)) return@operation false
            if (Build.VERSION.SDK_INT >= 33) gatt!!.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt!!.writeDescriptor(descriptor)
            }
        }
    }

    override fun clear(vararg opcodes: Int) {
        failure?.let { throw it }
        opcodes.forEach { opcode -> while (messages.getValue(opcode).tryReceive().isSuccess) { /* 丢弃上一阶段的通知 */ } }
    }

    override suspend fun send(bytes: ByteArray) {
        require(bytes.size <= 20)
        val characteristic = checkNotNull(writeCharacteristic)
        val type = when {
            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0 -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            else -> throw ProvisionException(19, "配网特征不支持写入")
        }
        operation("write", WRITE) {
            if (Build.VERSION.SDK_INT >= 33) gatt!!.writeCharacteristic(characteristic, bytes, type) == BluetoothStatusCodes.SUCCESS
            else {
                @Suppress("DEPRECATION")
                characteristic.value = bytes
                characteristic.writeType = type
                @Suppress("DEPRECATION")
                gatt!!.writeCharacteristic(characteristic)
            }
        }
    }

    override suspend fun receive(timeoutMs: Long, vararg opcodes: Int): BleCodec.Frame? {
        failure?.let { throw it }
        return withTimeoutOrNull(timeoutMs) {
            select { opcodes.forEach { opcode -> messages.getValue(opcode).onReceive { it } } }
        }
    }

    override fun close() {
        closed = true
        fail(ProvisionException(20, "连接已关闭"))
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
    }

    companion object {
        private fun uuid(short: String) = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
        val SERVICE: UUID = uuid("fff0")
        val WRITE: UUID = uuid("fff2")
        val NOTIFY: UUID = uuid("fff1")
        val CCCD: UUID = uuid("2902")

        suspend fun scan(context: Context, model: ScaleModel): List<BleDeviceInfo> {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                ?: throw ProvisionException(16, "此手机不支持蓝牙")
            if (!adapter.isEnabled) throw ProvisionException(16, "请先开启蓝牙")
            val scanner = adapter.bluetoothLeScanner ?: throw ProvisionException(16, "蓝牙扫描不可用")
            val devices = linkedMapOf<String, BleDeviceInfo>()
            val error = CompletableDeferred<Int>()
            val callback = object : ScanCallback() {
                override fun onScanResult(type: Int, result: ScanResult) {
                    val name = result.scanRecord?.deviceName ?: result.device.name.orEmpty()
                    if (model.bleName != null && name.contains(model.bleName, ignoreCase = true)) {
                        synchronized(devices) { devices[result.device.address] = BleDeviceInfo(name, result.device.address, result.rssi) }
                    }
                }
                override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach { onScanResult(0, it) }
                override fun onScanFailed(errorCode: Int) { error.complete(errorCode) }
            }
            try {
                withContext(Dispatchers.Main.immediate) {
                    scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
                }
                val code = withTimeoutOrNull(5_000) { error.await() }
                if (code != null) throw ProvisionException(17, "蓝牙扫描失败，状态 $code")
                return synchronized(devices) { devices.values.sortedByDescending { it.rssi } }
                    .ifEmpty { throw ProvisionException(17, "未发现 ${model.label}，请唤醒秤并进入配网模式后重试") }
            } finally { withContext(NonCancellable + Dispatchers.Main.immediate) { runCatching { scanner.stopScan(callback) } } }
        }
    }
}
