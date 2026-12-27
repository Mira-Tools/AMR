package org.qaqrevival.amr.unity.spine

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * A JSON rig can have millions of timeline values. Read setup data first even
 * if the exporter put animations first, then convert one animation at a time.
 * The JSON decoder skips the other fields without building their trees.
 */
internal class SkeletonDocument(text: String) {
    private val source = text.removePrefix("\uFEFF")

    fun setup(): JsonObject = json.decodeFromString(Setup, source)

    fun animations(consume: (String, JsonElement) -> Unit) {
        json.decodeFromString(Animations(consume), source)
    }

    private object Setup : DeserializationStrategy<JsonObject> {
        override val descriptor = buildClassSerialDescriptor("SpineSetup") {
            for (key in listOf("skeleton", "bones", "slots", "ik", "transform", "path", "skins", "events", "physics", "constraints")) {
                element(key, JsonElement.serializer().descriptor, isOptional = true)
            }
        }

        override fun deserialize(decoder: Decoder): JsonObject = decoder.decodeStructure(descriptor) {
            val fields = linkedMapOf<String, JsonElement>()
            while (true) {
                val i = decodeElementIndex(descriptor)
                if (i == CompositeDecoder.DECODE_DONE) break
                fields[descriptor.getElementName(i)] = decodeSerializableElement(descriptor, i, JsonElement.serializer())
            }
            JsonObject(fields)
        }
    }

    private class Animations(private val consume: (String, JsonElement) -> Unit) : DeserializationStrategy<Unit> {
        override val descriptor = animationSection

        override fun deserialize(decoder: Decoder) = decoder.decodeStructure(descriptor) {
            while (true) {
                val i = decodeElementIndex(descriptor)
                if (i == CompositeDecoder.DECODE_DONE) break
                decodeSerializableElement(descriptor, i, Entries(consume))
            }
        }
    }

    private class Entries(private val consume: (String, JsonElement) -> Unit) : DeserializationStrategy<Unit> {
        override val descriptor = animationMap

        override fun deserialize(decoder: Decoder) = decoder.decodeStructure(descriptor) {
            while (true) {
                val key = decodeElementIndex(descriptor)
                if (key == CompositeDecoder.DECODE_DONE) break
                val name = decodeStringElement(descriptor, key)
                val value = decodeElementIndex(descriptor)
                consume(name, decodeSerializableElement(descriptor, value, JsonElement.serializer()))
            }
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
        val animationMap = MapSerializer(String.serializer(), JsonElement.serializer()).descriptor
        val animationSection = buildClassSerialDescriptor("SpineAnimations") {
            element("animations", animationMap, isOptional = true)
        }
    }
}
