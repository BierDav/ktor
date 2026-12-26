/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.serialization.kotlinx.json

import io.ktor.http.*
import io.ktor.serialization.*
import io.ktor.serialization.kotlinx.*
import kotlinx.serialization.*
import kotlinx.serialization.json.*

/**
 * The default JSON configuration used in [KotlinxSerializationConverter]. The settings are:
 * - defaults are serialized
 * - pretty printing is disabled
 * - array polymorphism is disabled
 * - keys and values are quoted, non-quoted are not allowed
 *
 * See [Json] for more details.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.serialization.kotlinx.json.DefaultJson)
 */

public val DefaultJson: Json =
    Json {
        encodeDefaults = true
        isLenient = true
        allowSpecialFloatingPointValues = true
        allowStructuredMapKeys = true
        prettyPrint = false
        useArrayPolymorphism = false
    }

/**
 * Registers the `application/json` (or another specified [contentType]) content type
 * to the [ContentNegotiation] plugin using kotlinx.serialization.
 *
 * The example below shows how to register the JSON serializer with
 * customized serialization settings provided by JsonBuilder:
 * ```kotlin
 * install(ContentNegotiation) {
 *     json(Json {
 *         prettyPrint = true
 *         isLenient = true
 *     })
 * }
 * ```
 * You can learn more from the corresponding [client](https://ktor.io/docs/client-serialization.html#-3bcvpz_156) and [server](https://ktor.io/docs/server-serialization.html#-230zkf_173) documentation.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.serialization.kotlinx.json.json)
 *
 * @param json a format instance (optional)
 * @param contentType to register with, `application/json` by default
 */
public fun Configuration.json(
    json: Json = DefaultJson,
    contentType: ContentType = ContentType.Application.Json
) {
    serialization(contentType, json)
}

// DotKt: no jsonIo; there is no port of kotlinx-serialization-json-io.
