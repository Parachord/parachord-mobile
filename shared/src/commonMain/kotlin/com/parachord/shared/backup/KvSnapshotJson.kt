package com.parachord.shared.backup

import com.parachord.shared.store.KvValue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Settings as one frame: `{"key": {"t": "s", "v": "dark"}, …}`.
 *
 * Written by hand rather than through a sealed-class serializer so the file
 * stays easy to read with any JSON tool once it's been decrypted, and so a
 * value type added later doesn't change the shape of the others.
 */
internal object KvSnapshotJson {

    private const val TYPE_TEXT = "s"
    private const val TYPE_INT = "i"
    private const val TYPE_LONG = "l"
    private const val TYPE_FLOAT = "f"
    private const val TYPE_DOUBLE = "d"
    private const val TYPE_FLAG = "b"
    private const val TYPE_TEXTS = "a"

    fun encode(values: Map<String, KvValue>, json: Json): ByteArray {
        val root = buildJsonObject {
            for ((key, value) in values) {
                put(key, encodeValue(value))
            }
        }
        return json.encodeToString(JsonObject.serializer(), root).encodeToByteArray()
    }

    fun decode(bytes: ByteArray, json: Json): Map<String, KvValue> {
        val root = json.parseToJsonElement(bytes.decodeToString()).jsonObject
        val values = mutableMapOf<String, KvValue>()
        for ((key, element) in root) {
            decodeValue(element.jsonObject)?.let { values[key] = it }
        }
        return values
    }

    private fun encodeValue(value: KvValue): JsonObject = buildJsonObject {
        when (value) {
            is KvValue.Text -> {
                put("t", TYPE_TEXT)
                put("v", value.value)
            }
            is KvValue.IntValue -> {
                put("t", TYPE_INT)
                put("v", value.value)
            }
            is KvValue.LongValue -> {
                put("t", TYPE_LONG)
                put("v", value.value)
            }
            is KvValue.FloatValue -> {
                put("t", TYPE_FLOAT)
                put("v", value.value)
            }
            is KvValue.DoubleValue -> {
                put("t", TYPE_DOUBLE)
                put("v", value.value)
            }
            is KvValue.Flag -> {
                put("t", TYPE_FLAG)
                put("v", value.value)
            }
            is KvValue.Texts -> {
                put("t", TYPE_TEXTS)
                putJsonArray("v") { value.value.forEach { add(it) } }
            }
        }
    }

    private fun decodeValue(element: JsonObject): KvValue? {
        val type = element["t"]?.jsonPrimitive?.contentOrNull ?: return null
        val raw = element["v"] ?: return null
        return when (type) {
            TYPE_TEXT -> KvValue.Text(raw.jsonPrimitive.contentOrNull ?: return null)
            TYPE_INT -> KvValue.IntValue(raw.jsonPrimitive.intOrNull ?: return null)
            TYPE_LONG -> KvValue.LongValue(raw.jsonPrimitive.longOrNull ?: return null)
            TYPE_FLOAT -> KvValue.FloatValue(raw.jsonPrimitive.doubleOrNull?.toFloat() ?: return null)
            TYPE_DOUBLE -> KvValue.DoubleValue(raw.jsonPrimitive.doubleOrNull ?: return null)
            TYPE_FLAG -> KvValue.Flag(raw.jsonPrimitive.booleanOrNull ?: return null)
            TYPE_TEXTS -> KvValue.Texts(
                (raw as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    ?: return null,
            )
            else -> null
        }
    }
}
