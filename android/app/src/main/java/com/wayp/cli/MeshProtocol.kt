package com.wayp.cli

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** Matches mesh.c's RFCOMM channel and wire format exactly. */
const val MESH_RFCOMM_CHANNEL = 1
const val MESH_DEFAULT_TTL = 5
private const val FIELD_SEP = '\u0001'
private const val SEEN_EXPIRY_MS = 5 * 60 * 1000L

data class MeshMessage(val id: String, val ttl: Int, val nickname: String, val text: String)

private val random = SecureRandom()

fun generateMessageId(): String {
    val bytes = ByteArray(16)
    random.nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
}

fun buildPacket(id: String, ttl: Int, nickname: String, text: String): String =
    "$id$FIELD_SEP$ttl$FIELD_SEP$nickname$FIELD_SEP$text"

fun parsePacket(packet: String): MeshMessage? {
    val parts = packet.split(FIELD_SEP, limit = 4)
    if (parts.size != 4) return null
    val ttl = parts[1].toIntOrNull() ?: return null
    return MeshMessage(id = parts[0], ttl = ttl, nickname = parts[2], text = parts[3])
}

/** De-duplicates flooded messages the same way mesh.c's seen_cache does. */
class SeenCache {
    private val seenAt = ConcurrentHashMap<String, Long>()

    /** Returns true if this id was already seen recently (caller should drop it). */
    fun markAndCheckSeen(id: String): Boolean {
        val now = System.currentTimeMillis()
        seenAt.entries.removeIf { now - it.value > SEEN_EXPIRY_MS }
        val previous = seenAt.putIfAbsent(id, now)
        return previous != null
    }
}

/** Same 4-byte big-endian length-prefixed framing as client.c/server.c/mesh.c. */
const val MAX_MESSAGE_SIZE = 1024

@Throws(IOException::class)
fun sendMessage(out: DataOutputStream, message: String) {
    val bytes = message.toByteArray(Charsets.UTF_8)
    out.writeInt(bytes.size)
    out.write(bytes)
    out.flush()
}

@Throws(IOException::class)
fun recvMessage(input: DataInputStream): String? {
    val length = try {
        input.readInt()
    } catch (e: IOException) {
        return null
    }
    if (length < 0 || length > MAX_MESSAGE_SIZE) throw IOException("Bad message length: $length")
    val buffer = ByteArray(length)
    input.readFully(buffer)
    return String(buffer, Charsets.UTF_8)
}
