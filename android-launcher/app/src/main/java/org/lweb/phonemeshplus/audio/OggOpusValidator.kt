package org.lweb.phonemeshplus.audio

/** Structural Ogg page, checksum, and OpusHead validation shared by storage and playback. */
internal object OggOpusValidator {
    private val capture = byteArrayOf(0x4f, 0x67, 0x67, 0x53)
    private val opusHead = "OpusHead".toByteArray(Charsets.US_ASCII)

    fun isValid(bytes: ByteArray, maxBytes: Int = 32_768): Boolean {
        if (bytes.size < 27 || bytes.size > maxBytes) return false
        var offset = 0
        var expectedSequence = 0L
        var streamSerial: Long? = null
        var firstPacket = ByteArray(0)
        var firstPacketComplete = false
        var firstPage = true
        var sawEos = false
        while (offset < bytes.size) {
            if (bytes.size - offset < 27 ||
                !bytes.copyOfRange(offset, offset + 4).contentEquals(capture) ||
                bytes[offset + 4].toInt() != 0
            ) return false
            val flags = bytes[offset + 5].toInt() and 0xff
            if ((flags and 0xf8) != 0) return false
            val serial = readLe32(bytes, offset + 14)
            val sequence = readLe32(bytes, offset + 18)
            val storedCrc = readLe32(bytes, offset + 22)
            val segmentCount = bytes[offset + 26].toInt() and 0xff
            val headerEnd = offset + 27 + segmentCount
            if (headerEnd > bytes.size) return false
            if (firstPage) {
                if ((flags and 0x02) == 0 || (flags and 0x01) != 0 || sequence != 0L) return false
                streamSerial = serial
                firstPage = false
            } else {
                if (serial != streamSerial || sequence != expectedSequence || (flags and 0x02) != 0) return false
            }
            expectedSequence = sequence + 1
            var bodyLength = 0
            for (i in 0 until segmentCount) bodyLength += bytes[offset + 27 + i].toInt() and 0xff
            val pageEnd = headerEnd + bodyLength
            if (pageEnd > bytes.size) return false
            val page = bytes.copyOfRange(offset, pageEnd)
            for (i in 22..25) page[i] = 0
            if (oggCrc(page) != storedCrc) return false
            var bodyOffset = headerEnd
            for (i in 0 until segmentCount) {
                val lace = bytes[offset + 27 + i].toInt() and 0xff
                if (!firstPacketComplete) {
                    if (firstPacket.size + lace > 512) return false
                    firstPacket += bytes.copyOfRange(bodyOffset, bodyOffset + lace)
                    if (lace < 255) firstPacketComplete = true
                }
                bodyOffset += lace
            }
            if ((flags and 0x04) != 0) {
                if (pageEnd != bytes.size) return false
                sawEos = true
            } else if (pageEnd == bytes.size) return false
            offset = pageEnd
        }
        if (firstPage || !firstPacketComplete || !sawEos || firstPacket.size < 19) return false
        if (!firstPacket.copyOfRange(0, 8).contentEquals(opusHead)) return false
        val version = firstPacket[8].toInt() and 0xff
        val channels = firstPacket[9].toInt() and 0xff
        val mappingFamily = firstPacket[18].toInt() and 0xff
        if (version != 1 || channels !in 1..8) return false
        return when (mappingFamily) {
            0 -> channels <= 2 && firstPacket.size == 19
            1 -> firstPacket.size == 21 + channels &&
                (firstPacket[19].toInt() and 0xff) in 1..channels &&
                (firstPacket[20].toInt() and 0xff) <= (firstPacket[19].toInt() and 0xff)
            else -> false
        }
    }

    private fun readLe32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xff) or
            ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or
            ((bytes[offset + 3].toLong() and 0xff) shl 24)

    private fun oggCrc(page: ByteArray): Long {
        var crc = 0
        for (byte in page) {
            crc = crc xor ((byte.toInt() and 0xff) shl 24)
            repeat(8) {
                crc = if ((crc and Int.MIN_VALUE) != 0)
                    (crc shl 1) xor 0x04c11db7 else crc shl 1
            }
        }
        return crc.toLong() and 0xffffffffL
    }
}
