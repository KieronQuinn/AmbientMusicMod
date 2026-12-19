package com.kieronquinn.app.ambientmusicmod.utils.extensions

import java.nio.ByteBuffer
import java.nio.ByteOrder

fun ShortArray.toByteArray(): ByteArray {
    return ByteBuffer.allocate(size * 2)
        .order(ByteOrder.LITTLE_ENDIAN)
        .apply {
            asShortBuffer().put(this@toByteArray)
        }.array()
}

fun ShortArray.applyGain(gain: Float): ShortArray {
    if (isNotEmpty()) {
        for (i in indices) {
            this[i] = (this[i] * gain).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
    }
    return this
}