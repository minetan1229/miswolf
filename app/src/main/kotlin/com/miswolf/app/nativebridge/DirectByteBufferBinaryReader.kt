package com.miswolf.app.nativebridge

import com.miswolf.domain.contracts.BinaryReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

class DirectByteBufferBinaryReader(
    private val buffer: ByteBuffer,
    override val sizeBytes: Int,
) : BinaryReader {
    init {
        require(buffer.isDirect) { "DirectByteBuffer required" }
        require(sizeBytes in 0..buffer.capacity()) { "Invalid sizeBytes: $sizeBytes" }
        buffer.order(ByteOrder.LITTLE_ENDIAN)
    }

    override fun getByte(offset: Int): Byte = buffer.get(offset)

    override fun getU16Le(offset: Int): Int = buffer.getShort(offset).toInt() and 0xFFFF

    override fun getI16Le(offset: Int): Short = buffer.getShort(offset)

    override fun getU32Le(offset: Int): Long = buffer.getInt(offset).toLong() and 0xFFFFFFFFL

    override fun getF32Le(offset: Int): Float = buffer.getFloat(offset)

    override fun computeCrc32(length: Int): Long {
        val dup = buffer.duplicate()
        dup.position(0)
        dup.limit(length)
        val crc = CRC32()
        crc.update(dup)
        return crc.value
    }
}
