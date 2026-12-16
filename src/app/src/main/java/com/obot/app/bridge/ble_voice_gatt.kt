package com.obot.app.bridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import java.util.UUID

internal data class BleAudioPacket(
    val flags: Int,
    val seq: Int,
    val payload: ByteArray,
)

/**
 * 外设蓝牙语音 GATT 通道定义与二进制帧解包。
 * UUID 与帧头格式必须与 src/firmware/hid_bridge/voice_service.h、audio.h 保持一致。
 */
internal object BleVoiceGatt {
    val SERVICE_UUID: UUID = UUID.fromString("e6e2f001-5c8a-4a0e-9a3d-2f1b0c7d8e11")
    val AUDIO_UUID: UUID = UUID.fromString("e6e2f002-5c8a-4a0e-9a3d-2f1b0c7d8e11")
    val CONTROL_UUID: UUID = UUID.fromString("e6e2f003-5c8a-4a0e-9a3d-2f1b0c7d8e11")

    const val CMD_MUTE: Byte = 'm'.code.toByte()
    const val CMD_UNMUTE: Byte = 'u'.code.toByte()
    const val CMD_LISTEN: Byte = 'l'.code.toByte()
    const val CMD_TASK_START: Byte = 's'.code.toByte()
    const val CMD_TASK_IDLE: Byte = 'i'.code.toByte()

    /** 端侧强制手机麦：固件空闲短按改为推送开麦请求，不启动板载收音。 */
    const val CMD_PHONE_MIC_FORCED: Byte = 'p'.code.toByte()

    /** 端侧恢复自动跟随外设：板载麦就绪时空闲短按恢复板载收音。 */
    const val CMD_PHONE_MIC_AUTO: Byte = 'a'.code.toByte()

    const val FLAG_DATA = 0x00
    const val FLAG_START = 0x01
    const val FLAG_END = 0x02
    private const val HEADER_BYTES = 8
    private const val VERSION = 1

    fun parseAudioPacket(raw: ByteArray): BleAudioPacket? {
        if (raw.size < HEADER_BYTES) return null
        if (raw[0] != 'A'.code.toByte() || raw[1] != 'F'.code.toByte()) return null
        if ((raw[2].toInt() and 0xFF) != VERSION) return null
        val flags = raw[3].toInt() and 0xFF
        val seq = (raw[4].toInt() and 0xFF) or ((raw[5].toInt() and 0xFF) shl 8)
        val length = (raw[6].toInt() and 0xFF) or ((raw[7].toInt() and 0xFF) shl 8)
        if (HEADER_BYTES + length != raw.size) return null
        val payload = if (length == 0) ByteArray(0) else raw.copyOfRange(HEADER_BYTES, raw.size)
        return BleAudioPacket(flags = flags, seq = seq, payload = payload)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
    ): Boolean = if (Build.VERSION.SDK_INT >= 33) {
        gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
    } else {
        descriptor.value = value
        gatt.writeDescriptor(descriptor)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        writeType: Int = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(characteristic, value, writeType) == BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.writeType = writeType
            characteristic.setValue(value)
            gatt.writeCharacteristic(characteristic)
        }
    }
}
