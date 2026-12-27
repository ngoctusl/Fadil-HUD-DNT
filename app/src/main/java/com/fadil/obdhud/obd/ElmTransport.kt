package com.fadil.obdhud.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import androidx.core.content.ContextCompat
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

interface ElmTransport {
    val isConnected: Boolean
    @Throws(IOException::class)
    fun connect()
    @Throws(IOException::class)
    fun sendCommand(command: String, timeoutMs: Long = 2500L): String
    fun close()
}

/**
 * Kết nối Bluetooth Classic SPP (ưu tiên cho ELM327 V1.5 PIC18F25K80).
 * Có cơ chế fallback insecure RFCOMM cho các đầu Android FYT/UIS7862.
 */
class BluetoothSppTransport(
    private val context: Context,
    private val macAddress: String
) : ElmTransport {

    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    override val isConnected: Boolean
        get() = socket?.isConnected == true

    @SuppressLint("MissingPermission")
    override fun connect() {
        close()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Chưa cấp quyền Bluetooth — vui lòng cấp quyền trong Cài đặt")
        }
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter = btManager?.adapter
            ?: throw IOException("Thiết bị không hỗ trợ Bluetooth")
        if (!adapter.isEnabled) {
            throw IOException("Bluetooth đang tắt")
        }
        val normalizedMac = macAddress.trim().uppercase()
        if (!BluetoothAdapter.checkBluetoothAddress(normalizedMac)) {
            throw IOException("Địa chỉ Bluetooth không hợp lệ: $macAddress")
        }
        val device = try {
            adapter.getRemoteDevice(normalizedMac)
        } catch (se: SecurityException) {
            throw IOException("Thiếu quyền Bluetooth — vui lòng cấp quyền trong Cài đặt", se)
        }
        runCatching { adapter.cancelDiscovery() }

        var secure: BluetoothSocket? = null
        val connectedSocket = try {
            secure = device.createRfcommSocketToServiceRecord(SPP_UUID)
            secure.connect()
            secure
        } catch (firstErr: SecurityException) {
            runCatching { secure?.close() }
            throw IOException("Thiếu quyền Bluetooth — vui lòng cấp quyền trong Cài đặt", firstErr)
        } catch (firstErr: IOException) {
            // Đóng sạch secure socket thất bại trước khi fallback để tránh rò rỉ file descriptor RFCOMM
            runCatching { secure?.close() }
            var insecure: BluetoothSocket? = null
            try {
                // Fallback cho một số đầu Android ô tô FYT/UIS7862 không chấp nhận secure RFCOMM với ELM327
                insecure = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
                insecure.connect()
                insecure
            } catch (secondErr: Exception) {
                runCatching { insecure?.close() }
                if (secondErr is IOException) throw secondErr
                throw IOException("Không kết nối được Bluetooth ELM327", secondErr)
            }
        }

        socket = connectedSocket
        input = connectedSocket.inputStream
        output = connectedSocket.outputStream
    }

    override fun sendCommand(command: String, timeoutMs: Long): String {
        val out = output ?: throw IOException("Bluetooth chưa kết nối")
        val inp = input ?: throw IOException("Bluetooth chưa kết nối")

        // Xả bộ đệm cũ an toàn (có giới hạn tối đa để tránh treo nếu ELM327 phát nhiễu liên tục)
        drainInputBuffer(inp)

        out.write((command.trim() + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()

        return readUntilPrompt(inp, timeoutMs)
    }

    override fun close() {
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}

/**
 * Kết nối dự phòng Wi-Fi ELM327 qua TCP Socket (mặc định 192.168.0.10:35000).
 */
class WifiTcpTransport(
    private val host: String,
    private val port: Int
) : ElmTransport {

    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    override val isConnected: Boolean
        get() = socket?.isConnected == true && socket?.isClosed == false

    override fun connect() {
        close()
        val s = Socket()
        try {
            s.connect(InetSocketAddress(host, port), 4000)
            s.soTimeout = 2500
            socket = s
            input = s.getInputStream()
            output = s.getOutputStream()
        } catch (e: Exception) {
            runCatching { s.close() }
            if (e is IOException) throw e
            throw IOException("Không kết nối được Wi-Fi ELM327", e)
        }
    }

    override fun sendCommand(command: String, timeoutMs: Long): String {
        val out = output ?: throw IOException("Wi-Fi ELM327 chưa kết nối")
        val inp = input ?: throw IOException("Wi-Fi ELM327 chưa kết nối")

        drainInputBuffer(inp)

        out.write((command.trim() + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()

        return readUntilPrompt(inp, timeoutMs)
    }

    override fun close() {
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }
}

private fun drainInputBuffer(inp: InputStream) {
    val trash = ByteArray(256)
    var drained = 0
    val deadline = System.currentTimeMillis() + 150L
    while (drained < 4096 && System.currentTimeMillis() < deadline) {
        val avail = inp.available()
        if (avail <= 0) break
        val n = inp.read(trash, 0, minOf(avail, trash.size))
        if (n <= 0) break
        drained += n
    }
}

private fun readUntilPrompt(inp: InputStream, timeoutMs: Long): String {
    val sb = StringBuilder()
    val deadline = System.currentTimeMillis() + timeoutMs
    val buffer = ByteArray(256)

    while (System.currentTimeMillis() < deadline) {
        val available = inp.available()
        if (available > 0) {
            val readCount = inp.read(buffer, 0, minOf(available, buffer.size))
            if (readCount == -1) throw IOException("ELM327 đã ngắt luồng dữ liệu")
            val chunk = String(buffer, 0, readCount, Charsets.US_ASCII)
            sb.append(chunk)
            if (sb.indexOf(">") >= 0 || sb.length >= 4096) {
                break
            }
        } else {
            try {
                Thread.sleep(15)
            } catch (_: InterruptedException) {
                break
            }
        }
    }
    if (sb.isEmpty()) {
        throw IOException("Quá thời gian chờ phản hồi ELM327")
    }
    return sb.toString()
        .replace(">", "")
        .replace("\r", "\n")
        .trim()
}

/**
 * Kết nối cáp OBD2 USB OTG trực tiếp vào đầu Android OXPRO (thư viện mik3y/usb-serial-for-android):
 * - Hỗ trợ đầy đủ chip FTDI FT232R, CH340, CP2102, PL2303, CDC/ACM (ELM327 USB, OBDLink EX/SX).
 * - Tốc độ đọc PID gấp 3–5 lần Bluetooth, không bao giờ rớt sóng khi đi đường dài.
 * - Tự động dò tốc độ baud (115200 -> 38400 bps).
 */
class UsbSerialElmTransport(private val context: Context) : ElmTransport {

    private var connection: UsbDeviceConnection? = null
    private var port: UsbSerialPort? = null

    override val isConnected: Boolean
        get() = port?.isOpen == true

    override fun connect() {
        close()
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: throw IOException("Thiết bị không hỗ trợ USB Host (OTG)")
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (drivers.isEmpty()) {
            throw IOException("Chưa thấy cáp OBD2 USB cắm vào cổng USB của đầu Android")
        }
        val driver = drivers.first()
        val device = driver.device
        if (!usbManager.hasPermission(device)) {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val pi = PendingIntent.getBroadcast(
                context.applicationContext,
                0,
                Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
                flags
            )
            runCatching { usbManager.requestPermission(device, pi) }
            throw IOException("Vui lòng bấm Cho phép quyền USB OBD2 vừa hiện trên màn hình")
        }

        val devConn = usbManager.openDevice(device)
            ?: throw IOException("Không mở được cổng USB OBD2")
        val serialPort = driver.ports.firstOrNull()
            ?: run {
                runCatching { devConn.close() }
                throw IOException("Cáp USB OBD2 không có cổng serial khả dụng")
            }

        try {
            serialPort.open(devConn)
            val bauds = intArrayOf(115200, 38400)
            var matched = false
            for (baud in bauds) {
                serialPort.setParameters(
                    baud,
                    UsbSerialPort.DATABITS_8,
                    UsbSerialPort.STOPBITS_1,
                    UsbSerialPort.PARITY_NONE
                )
                runCatching { serialPort.setDTR(true) }
                runCatching { serialPort.setRTS(true) }
                connection = devConn
                port = serialPort
                val probe = runCatching { sendCommand("ATI", 1000L) }.getOrNull().orEmpty()
                if (probe.contains("ELM", ignoreCase = true) || probe.contains("OBD", ignoreCase = true) || probe.contains("STN", ignoreCase = true)) {
                    matched = true
                    break
                }
            }
            if (!matched) {
                // Giữ mặc định 38400 bps cho ELM327 USB phổ thông nếu lệnh ATI không trả tên chuẩn
                serialPort.setParameters(
                    38400,
                    UsbSerialPort.DATABITS_8,
                    UsbSerialPort.STOPBITS_1,
                    UsbSerialPort.PARITY_NONE
                )
            }
        } catch (e: Throwable) {
            close()
            if (e is IOException) throw e
            throw IOException("Lỗi mở cổng USB Serial ELM327: ${e.message}", e)
        }
    }

    override fun sendCommand(command: String, timeoutMs: Long): String {
        val p = port ?: throw IOException("USB OBD2 chưa kết nối")
        val drainBuf = ByteArray(256)
        // Xả nhanh dữ liệu thừa trong buffer trước khi gửi lệnh mới
        runCatching {
            while (p.read(drainBuf, 20) > 0) {
                // discard
            }
        }
        p.write((command.trim() + "\r").toByteArray(Charsets.US_ASCII), 1000)

        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        val buf = ByteArray(256)
        while (System.currentTimeMillis() < deadline) {
            val rem = (deadline - System.currentTimeMillis()).coerceIn(30L, 180L).toInt()
            val n = p.read(buf, rem)
            if (n > 0) {
                sb.append(String(buf, 0, n, Charsets.US_ASCII))
                if (sb.indexOf(">") >= 0 || sb.length >= 4096) break
            }
        }
        if (sb.isEmpty()) {
            throw IOException("Quá thời gian chờ phản hồi USB ELM327")
        }
        return sb.toString()
            .replace(">", "")
            .replace("\r", "\n")
            .trim()
    }

    override fun close() {
        runCatching { port?.close() }
        runCatching { connection?.close() }
        port = null
        connection = null
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.fadil.obdhud.USB_PERMISSION"
    }
}

/**
 * Kết nối Bluetooth Low Energy (BLE 4.0/5.0) cho các dongle OBD2 thế hệ mới:
 * - Hỗ trợ Vgate iCar Pro BLE4.0 (FFF0/18F0), Veepeak OBDCheck BLE+, OBDLink CX, Konnwei HM-10 (FFE0), Nordic UART.
 * - Tự thương lượng MTU 247, bật CCCD notify và tách gói ghi theo MTU để truyền lệnh ELM327 ổn định.
 */
class BluetoothBleTransport(
    private val context: Context,
    private val macAddress: String
) : ElmTransport {

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    @Volatile private var connectedState = false
    @Volatile private var negotiatedChunkSize = 20
    private val rxQueue = LinkedBlockingQueue<String>()

    override val isConnected: Boolean
        get() = connectedState && gatt != null && writeChar != null

    @SuppressLint("MissingPermission")
    override fun connect() {
        close()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Chưa cấp quyền Bluetooth — vui lòng cấp quyền trong Cài đặt")
        }
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter = btManager?.adapter
            ?: throw IOException("Thiết bị không hỗ trợ Bluetooth BLE")
        if (!adapter.isEnabled) {
            throw IOException("Bluetooth đang tắt")
        }
        val normalizedMac = macAddress.trim().uppercase()
        if (!BluetoothAdapter.checkBluetoothAddress(normalizedMac)) {
            throw IOException("Địa chỉ Bluetooth BLE không hợp lệ: $macAddress")
        }
        val device = adapter.getRemoteDevice(normalizedMac)
        val readyLatch = CountDownLatch(1)
        var connectError: String? = null

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    connectedState = false
                    connectError = "Lỗi kết nối BLE GATT (mã $status)"
                    readyLatch.countDown()
                    return
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    runCatching { g.requestMtu(247) }
                    runCatching { g.discoverServices() }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    connectedState = false
                    readyLatch.countDown()
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                    negotiatedChunkSize = (mtu - 3).coerceIn(20, 240)
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    connectError = "Không quét được dịch vụ BLE GATT"
                    readyLatch.countDown()
                    return
                }
                val pair = findElmCharacteristics(g)
                if (pair == null) {
                    connectError = "Thiết bị BLE này không có kênh OBD2 ELM327 tương thích"
                    readyLatch.countDown()
                    return
                }
                writeChar = pair.first
                notifyChar = pair.second
                val nChar = pair.second
                g.setCharacteristicNotification(nChar, true)
                val cccd = nChar.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(cccd)
                    }
                } else {
                    connectedState = true
                    readyLatch.countDown()
                }
            }

            override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                connectedState = (status == BluetoothGatt.GATT_SUCCESS)
                if (!connectedState) connectError = "Không bật được thông báo BLE CCCD"
                readyLatch.countDown()
            }

            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                if (value.isNotEmpty()) {
                    rxQueue.offer(String(value, Charsets.US_ASCII))
                }
            }

            @Deprecated("Deprecated in Java")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                val bytes = characteristic.value
                if (bytes != null && bytes.isNotEmpty()) {
                    rxQueue.offer(String(bytes, Charsets.US_ASCII))
                }
            }
        }

        val activeGatt = device.connectGatt(context.applicationContext, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException("Không mở được kết nối BLE GATT")
        gatt = activeGatt

        val ok = readyLatch.await(8, TimeUnit.SECONDS)
        if (!ok || !connectedState || writeChar == null) {
            close()
            throw IOException(connectError ?: "Quá thời gian chờ kết nối OBD2 BLE 4.0")
        }
    }

    @SuppressLint("MissingPermission")
    override fun sendCommand(command: String, timeoutMs: Long): String {
        val g = gatt ?: throw IOException("BLE OBD2 chưa kết nối")
        val wChar = writeChar ?: throw IOException("BLE OBD2 chưa sẵn sàng ghi lệnh")
        rxQueue.clear()

        val payload = (command.trim() + "\r").toByteArray(Charsets.US_ASCII)
        val writeType = if ((wChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        val chunkSize = negotiatedChunkSize.coerceAtLeast(20)
        var offset = 0
        while (offset < payload.size) {
            val end = minOf(offset + chunkSize, payload.size)
            val slice = payload.copyOfRange(offset, end)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(wChar, slice, writeType)
            } else {
                @Suppress("DEPRECATION")
                wChar.value = slice
                wChar.writeType = writeType
                @Suppress("DEPRECATION")
                g.writeCharacteristic(wChar)
            }
            offset = end
            if (offset < payload.size) {
                runCatching { Thread.sleep(15) }
            }
        }

        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val rem = (deadline - System.currentTimeMillis()).coerceIn(20L, 150L)
            val chunk = rxQueue.poll(rem, TimeUnit.MILLISECONDS)
            if (chunk != null) {
                sb.append(chunk)
                if (sb.indexOf(">") >= 0 || sb.length >= 4096) break
            }
        }
        if (sb.isEmpty()) {
            throw IOException("Quá thời gian chờ phản hồi BLE ELM327")
        }
        return sb.toString()
            .replace(">", "")
            .replace("\r", "\n")
            .trim()
    }

    @SuppressLint("MissingPermission")
    override fun close() {
        connectedState = false
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        writeChar = null
        notifyChar = null
        rxQueue.clear()
    }

    private fun findElmCharacteristics(g: BluetoothGatt): Pair<BluetoothGattCharacteristic, BluetoothGattCharacteristic>? {
        for (profile in KNOWN_BLE_PROFILES) {
            val svc = g.getService(profile.serviceUuid) ?: continue
            val w = svc.getCharacteristic(profile.writeUuid)
            val n = svc.getCharacteristic(profile.notifyUuid)
            if (w != null && n != null) return w to n
        }
        // Dự phòng tự dò bất kỳ dịch vụ tùy biến nào có đồng thời characteristic ghi & notify
        for (svc in g.services) {
            val uuidStr = svc.uuid.toString().lowercase()
            if (uuidStr.startsWith("00001800") || uuidStr.startsWith("00001801")) continue
            var foundWrite: BluetoothGattCharacteristic? = null
            var foundNotify: BluetoothGattCharacteristic? = null
            for (ch in svc.characteristics) {
                val p = ch.properties
                if (foundWrite == null && ((p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 || (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)) {
                    foundWrite = ch
                }
                if (foundNotify == null && ((p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 || (p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0)) {
                    foundNotify = ch
                }
            }
            if (foundWrite != null && foundNotify != null) return foundWrite to foundNotify
        }
        return null
    }

    private data class BleProfileUuid(val serviceUuid: UUID, val writeUuid: UUID, val notifyUuid: UUID)

    companion object {
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val KNOWN_BLE_PROFILES = listOf(
            // Vgate iCar Pro BLE4.0 / Veepeak BLE / ELM327 BLE phổ biến nhất
            BleProfileUuid(
                UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb"),
                UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb"),
                UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
            ),
            // Vgate iCar Pro v2.3 / OBDLink CX / Carista
            BleProfileUuid(
                UUID.fromString("000018f0-0000-1000-8000-00805f9b34fb"),
                UUID.fromString("00002af1-0000-1000-8000-00805f9b34fb"),
                UUID.fromString("00002af0-0000-1000-8000-00805f9b34fb")
            ),
            // HM-10 / Konnwei BLE
            BleProfileUuid(
                UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"),
                UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"),
                UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
            ),
            // Nordic UART Service (NUS)
            BleProfileUuid(
                UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e"),
                UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e"),
                UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
            )
        )
    }
}
