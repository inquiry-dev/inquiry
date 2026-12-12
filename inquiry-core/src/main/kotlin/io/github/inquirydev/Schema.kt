package io.github.inquirydev

import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put

internal fun SerialDescriptor.schema(parents: Set<String> = emptySet()): JsonObject {
    require(serialName !in parents) { "Use an explicit schema for recursive types" }
    val fields = 0 until elementsCount
    fun child(index: Int) = getElementDescriptor(index).schema(
        if (kind == StructureKind.CLASS) parents + serialName else parents,
    )
    val base = buildJsonObject {
        when (kind) {
            StructureKind.CLASS, StructureKind.OBJECT -> {
                put("type", "object")
                put("properties", buildJsonObject {
                    for (i in fields) put(getElementName(i), child(i))
                })
                put("required", buildJsonArray {
                    for (i in fields) if (!isElementOptional(i)) add(getElementName(i))
                })
                put("additionalProperties", false)
            }
            StructureKind.LIST -> {
                put("type", "array")
                put("items", child(0))
            }
            StructureKind.MAP -> {
                require(getElementDescriptor(0).kind == PrimitiveKind.STRING) { "Expected string map keys" }
                put("type", "object")
                put("additionalProperties", child(1))
            }
            SerialKind.ENUM -> {
                put("type", "string")
                put("enum", buildJsonArray { for (i in fields) add(getElementName(i)) })
            }
            PrimitiveKind.STRING, PrimitiveKind.CHAR -> put("type", "string")
            PrimitiveKind.BOOLEAN -> put("type", "boolean")
            PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> put("type", "number")
            PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG -> put("type", "integer")
            else -> throw IllegalArgumentException("Use an explicit schema for $serialName")
        }
    }
    if (!isNullable) return base
    return buildJsonObject {
        put("anyOf", buildJsonArray {
            add(base)
            add(buildJsonObject { put("type", "null") })
        })
    }
}
