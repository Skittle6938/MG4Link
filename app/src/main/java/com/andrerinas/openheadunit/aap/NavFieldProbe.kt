package com.andrerinas.openheadunit.aap

import com.google.protobuf.ByteString
import com.google.protobuf.Message
import com.google.protobuf.UnknownFieldSet

/**
 * Lists the fields of the phone's navigation messages that this app's protocol files do not know,
 * to find out whether Maps sends more than distance and time to arrival, such as the battery left at
 * arrival (#86). Read in logcat under [TAG], on the car only: never written to the app's log files,
 * which are posted on GitHub. Strings and bytes give their length only, never their content.
 */
internal object NavFieldProbe {
    const val TAG = "MG4LinkNavFields"

    /** At most one line a minute per message kind while its unknown fields keep the same shape. */
    private const val REPEAT_MS = 60_000L
    private const val MAX_DEPTH = 6

    private class Seen(var shape: String, var atMs: Long)

    private val seen = HashMap<String, Seen>()

    /** Unknown fields anywhere in [message], as "path#number varint=12", "path#number bytes(8)", ... */
    fun unknownFields(message: Message): List<String> = mutableListOf<String>().also { walk(message, "", it, 0) }

    private fun walk(message: Message, path: String, out: MutableList<String>, depth: Int) {
        describe(message.unknownFields, path, out, depth)
        if (depth >= MAX_DEPTH) return
        for ((field, value) in message.allFields) {
            val name = if (path.isEmpty()) field.name else "$path.${field.name}"
            when (value) {
                is Message -> walk(value, name, out, depth + 1)
                is List<*> -> value.forEachIndexed { i, item -> if (item is Message) walk(item, "$name[$i]", out, depth + 1) }
            }
        }
    }

    private fun describe(set: UnknownFieldSet, path: String, out: MutableList<String>, depth: Int) {
        for ((number, field) in set.asMap()) {
            val at = "$path#$number"
            field.varintList.forEach { out.add("$at varint=$it") }
            field.fixed32List.forEach { out.add("$at fixed32=$it (float ${java.lang.Float.intBitsToFloat(it)})") }
            field.fixed64List.forEach { out.add("$at fixed64=$it (double ${java.lang.Double.longBitsToDouble(it)})") }
            field.lengthDelimitedList.forEach { bytes ->
                val nested = nestedMessage(bytes)
                if (nested != null && depth < MAX_DEPTH) describe(nested, at, out, depth + 1)
                else out.add("$at bytes(${bytes.size()})")
            }
            field.groupList.forEach { describe(it, "$at{group}", out, depth + 1) }
        }
    }

    /** A length-delimited field that reads as a message with fields; null for text and plain bytes. */
    private fun nestedMessage(bytes: ByteString): UnknownFieldSet? {
        if (bytes.isEmpty) return null
        // Readable text is a string (a name, an address): its length only.
        if (bytes.toByteArray().all { it in 0x20..0x7e || it < 0 }) return null
        return runCatching { UnknownFieldSet.parseFrom(bytes) }.getOrNull()?.takeIf { it.asMap().isNotEmpty() }
    }

    /**
     * Logs the unknown fields of one message of [kind]: when their shape changes (or once to say there
     * are none), then at most every [REPEAT_MS] while they stay the same.
     */
    fun check(kind: String, message: Message, nowMs: Long) {
        val fields = runCatching { unknownFields(message) }.getOrElse { return }
        val shape = fields.joinToString(" ") { it.substringBefore(' ') }
        val line = synchronized(seen) {
            val last = seen[kind]
            val log = when {
                last == null || last.shape != shape -> true
                fields.isNotEmpty() && nowMs - last.atMs >= REPEAT_MS -> true
                else -> false
            }
            if (!log) return
            seen[kind] = Seen(shape, nowMs)
            if (fields.isEmpty()) "$kind: no unknown field" else "$kind: ${fields.joinToString(", ")}"
        }
        android.util.Log.i(TAG, line)
    }

    /** A new navigation: each kind is reported again. */
    fun reset() = synchronized(seen) { seen.clear() }
}
