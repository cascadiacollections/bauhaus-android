package com.cascadiacollections.bauhaus.data

import kotlin.math.floor
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Decodes [text] as [serializer]'s type, dropping any value whose JSON shape
 * does not fit its field, so the field's default applies instead of the whole
 * document failing.
 *
 * The service's documents are assembled from many museum APIs and copied
 * through as they come. A numeric year in `date`, a string where `license_details`
 * belongs, or a stray entry in `variants` used to fail the whole day: no
 * metadata in the app, and a permanent failure in the worker, though the image
 * itself was fine. Scalars are read across types where the meaning is
 * unambiguous (`1889` as the text `"1889"`, `"3736"` or `3736.0` as the number
 * 3736); anything else is dropped. Text that is not JSON at all, or whose top
 * level is not an object, still fails.
 */
internal fun <T> Json.decodeLeniently(serializer: KSerializer<T>, text: String): T {
    val conformed = conform(parseToJsonElement(text), serializer.descriptor)
        ?: throw SerializationException("Expected a JSON object for ${serializer.descriptor.serialName}")
    return decodeFromJsonElement(serializer, conformed)
}

/**
 * [element] reshaped to fit [descriptor], or `null` when it cannot. A `null`
 * inside an object is kept, for `coerceInputValues` to turn into the default.
 */
@OptIn(ExperimentalSerializationApi::class)
private fun conform(element: JsonElement, descriptor: SerialDescriptor): JsonElement? = when (descriptor.kind) {
    StructureKind.CLASS -> (element as? JsonObject)?.let { obj ->
        JsonObject(
            obj.mapNotNull { (key, value) ->
                val index = descriptor.getElementIndex(key)
                when {
                    index == CompositeDecoder.UNKNOWN_NAME || value is JsonNull -> key to value
                    else -> conform(value, descriptor.getElementDescriptor(index))?.let { key to it }
                }
            }.toMap()
        )
    }

    StructureKind.LIST -> (element as? JsonArray)?.let { array ->
        val itemDescriptor = descriptor.getElementDescriptor(0)
        JsonArray(array.filterNot { it is JsonNull }.mapNotNull { conform(it, itemDescriptor) })
    }

    PrimitiveKind.STRING -> (element as? JsonPrimitive)?.let { JsonPrimitive(it.content) }

    PrimitiveKind.INT -> element.wholeNumber()?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.let(::JsonPrimitive)

    PrimitiveKind.LONG -> element.wholeNumber()?.let(::JsonPrimitive)

    else -> element
}

/** This value as a whole number, whether written `3736`, `"3736"` or `3736.0`; `null` otherwise. */
private fun JsonElement.wholeNumber(): Long? {
    val content = (this as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content?.trim().orEmpty()
    return content.toLongOrNull() ?: content.toDoubleOrNull()
        ?.takeIf { it == floor(it) && it >= Long.MIN_VALUE.toDouble() && it < Long.MAX_VALUE.toDouble() }
        ?.toLong()
}
