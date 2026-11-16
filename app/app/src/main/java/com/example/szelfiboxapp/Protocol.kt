package com.example.szelfiboxapp

import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer

object Config {
    const val PORT = 7000

    // Preview stream. Must be exactly 3:2.
    const val PREVIEW_W = 720
    const val PREVIEW_H = 480
    const val PREVIEW_FPS = 24
    const val PREVIEW_JPEG_QUALITY = 75

    // Still. Target ~12 MP (plenty for print, safe for memory).
    // Set to null for the highest resolution the camera offers
    // (memory use grows; 50 MP+ stills need a lot of heap).
    val STILL_TARGET: Size? = Size(4032, 3024)
    const val STILL_JPEG_QUALITY = 95

    // Keep a copy of each still on the phone (handy for testing).
    const val SAVE_COPY_ON_PHONE = true

    const val TARGET_ROTATION = Surface.ROTATION_90

    init {
        require(PREVIEW_W * 2 == PREVIEW_H * 3) { "preview size must be exactly 3:2" }
    }
}

/**
 * Wire format. Every frame:  u32 BE length | u8 type | payload     (length = 1 + payload size)
 * This is exactly tokio_util's LengthDelimitedCodec default (raise max_frame_length for photos).
 *
 * phone -> host
 *   HELLO   0x01  UTF-8 JSON (sent once on connect)
 *   PREVIEW 0x02  u32 seq | JPEG
 *   PHOTO   0x03  u32 request_id | u32 width | u32 height | JPEG   (request_id 0 = Capture button on phone)
 *   ERROR   0x04  u32 request_id | UTF-8 message
 * host -> phone
 *   TAKE_PHOTO 0x10  u32 request_id (use 1 and up)
 */
object Proto {
    const val VERSION = 1
    const val HELLO: Byte = 0x01
    const val PREVIEW: Byte = 0x02
    const val PHOTO: Byte = 0x03
    const val ERROR: Byte = 0x04
    const val TAKE_PHOTO: Byte = 0x10

    const val MAX_INBOUND = 64 * 1024

    fun u32(v: Int): ByteArray = ByteBuffer.allocate(4).putInt(v).array()

    fun frame(type: Byte, vararg parts: ByteArray): ByteArray {
        val payload = parts.sumOf { it.size }
        val buf = ByteBuffer.allocate(4 + 1 + payload)
        buf.putInt(1 + payload).put(type)
        parts.forEach { buf.put(it) }
        return buf.array()
    }
}