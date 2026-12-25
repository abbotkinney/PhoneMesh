package org.lweb.node

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * USB CDC ACM byte-stream transport for the repository's SLIP-framed,
 * exact 13-byte RP13 serial contract (serial_hello_world.py).
 */
class UsbCdcRp13Transport(
    context: Context,
    private val deviceName: String,
    private val onFrame: (ByteArray) -> Unit,
    private val baudRate: Int = 115200
) {
    private val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var connection: UsbDeviceConnection? = null
    private var input: UsbEndpoint? = null
    private var output: UsbEndpoint? = null
    private var controlInterface: UsbInterface? = null
    private var dataInterface: UsbInterface? = null
    private val running = AtomicBoolean(false)

    fun start() {
        if (running.get()) return
        val device = manager.deviceList.values.firstOrNull { it.deviceName == deviceName }
            ?: throw IllegalStateException("USB serial device is no longer attached")
        val control = (0 until device.interfaceCount).map { device.getInterface(it) }
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_COMM }
            ?: throw IllegalStateException("USB device has no CDC control interface")
        val data = (0 until device.interfaceCount).map { device.getInterface(it) }
            .firstOrNull { it.interfaceClass == 0x0A }
            ?: throw IllegalStateException("USB device has no CDC data interface")
        val inEndpoint = (0 until data.endpointCount).map { data.getEndpoint(it) }
            .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }
            ?: throw IllegalStateException("USB CDC bulk-IN endpoint missing")
        val outEndpoint = (0 until data.endpointCount).map { data.getEndpoint(it) }
            .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }
            ?: throw IllegalStateException("USB CDC bulk-OUT endpoint missing")
        val opened = manager.openDevice(device) ?: throw IllegalStateException("Android could not open USB device")
        try {
            if (!opened.claimInterface(control, true)) throw IllegalStateException("Could not claim CDC control interface")
            if (!opened.claimInterface(data, true)) throw IllegalStateException("Could not claim CDC data interface")
            val coding = byteArrayOf(
                (baudRate and 0xff).toByte(), ((baudRate ushr 8) and 0xff).toByte(),
                ((baudRate ushr 16) and 0xff).toByte(), ((baudRate ushr 24) and 0xff).toByte(),
                0, 0, 8
            )
            val configured = opened.controlTransfer(0x21, 0x20, 0, control.id, coding, coding.size, 1000)
            if (configured < 0) throw IllegalStateException("CDC SET_LINE_CODING failed")
            opened.controlTransfer(0x21, 0x22, 3, control.id, null, 0, 1000)
            connection = opened
            input = inEndpoint
            output = outEndpoint
            controlInterface = control
            dataInterface = data
            running.set(true)
            thread(name = "lweb-usb-cdc-rp13", isDaemon = true) { readLoop(opened, inEndpoint) }
        } catch (error: Exception) {
            runCatching { opened.releaseInterface(data) }
            runCatching { opened.releaseInterface(control) }
            opened.close()
            throw error
        }
    }

    @Synchronized
    fun sendFrame(frame: ByteArray) {
        require(frame.size == 13) { "USB serial RP13 payload must be exactly 13 bytes" }
        require((frame[0].toInt() and 0x3f) == 0x01) {
            "Unauthenticated USB transport sends HELLO discovery frames only"
        }
        val conn = connection ?: throw IllegalStateException("USB serial transport is not running")
        val endpoint = output ?: throw IllegalStateException("USB serial OUT endpoint unavailable")
        val encoded = slipEncode(frame)
        val sent = conn.bulkTransfer(endpoint, encoded, encoded.size, 2000)
        if (sent != encoded.size) throw IllegalStateException("USB CDC write incomplete")
    }

    private fun readLoop(conn: UsbDeviceConnection, endpoint: UsbEndpoint) {
        val decoder = SlipDecoder()
        val buffer = ByteArray(256)
        while (running.get()) {
            val count = conn.bulkTransfer(endpoint, buffer, buffer.size, 250)
            if (count > 0) decoder.feed(buffer.copyOf(count)).forEach { frame ->
                try {
                    onFrame(frame)
                } catch (error: Exception) {
                    android.util.Log.w("LWebUSB", "USB CDC RP13 ingress callback failed", error)
                }
            }
        }
    }

    fun statusJson(): org.json.JSONObject {
        val attached = manager.deviceList.values.any { it.deviceName == deviceName }
        return org.json.JSONObject()
            .put("service", "usb-cdc-slip")
            .put("running", running.get() && connection != null && attached)
            .put("device_attached", attached)
            .put("connection_open", connection != null)
            .put("baud_rate", baudRate)
            .put("frame_length", 13)
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        val conn = connection
        connection = null
        if (conn != null) {
            controlInterface?.let { runCatching { conn.releaseInterface(it) } }
            dataInterface?.let { runCatching { conn.releaseInterface(it) } }
            runCatching { conn.close() }
        }
        input = null
        output = null
        controlInterface = null
        dataInterface = null
    }

    private fun slipEncode(frame: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0xC0)
        frame.forEach { byte ->
            when (byte.toInt() and 0xff) {
                0xC0 -> { out.write(0xDB); out.write(0xDC) }
                0xDB -> { out.write(0xDB); out.write(0xDD) }
                else -> out.write(byte.toInt() and 0xff)
            }
        }
        out.write(0xC0)
        return out.toByteArray()
    }

    private class SlipDecoder {
        private val buffer = ByteArrayOutputStream()
        private var escaped = false
        private var discard = false

        fun feed(bytes: ByteArray): List<ByteArray> {
            val frames = mutableListOf<ByteArray>()
            bytes.forEach { value ->
                when (value.toInt() and 0xff) {
                    0xC0 -> {
                        if (!discard && !escaped && buffer.size() == 13) frames.add(buffer.toByteArray())
                        buffer.reset()
                        escaped = false
                        discard = false
                    }
                    else -> if (!discard) {
                        val b = value.toInt() and 0xff
                        if (escaped) {
                            when (b) {
                                0xDC -> buffer.write(0xC0)
                                0xDD -> buffer.write(0xDB)
                                else -> discard = true
                            }
                            escaped = false
                        } else if (b == 0xDB) escaped = true
                        else buffer.write(b)
                        if (buffer.size() > 13) discard = true
                    }
                }
            }
            return frames
        }
    }
}
