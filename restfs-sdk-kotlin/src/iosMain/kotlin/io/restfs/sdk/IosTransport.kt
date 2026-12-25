package io.restfs.sdk

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import okio.ByteString.Companion.toByteString

internal actual fun now() = Clock.System.now().epochSeconds
internal actual fun epoch(instant: String) = Instant.parse(instant).epochSeconds
internal actual fun sha256(data: ByteArray) = data.toByteString().sha256().hex()

internal actual fun platformClient() = HttpClient(Darwin) { configureRestFs() }
