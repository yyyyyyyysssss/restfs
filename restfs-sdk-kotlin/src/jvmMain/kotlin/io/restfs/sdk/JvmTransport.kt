package io.restfs.sdk

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.security.MessageDigest
import java.time.Instant

internal actual fun now() = Instant.now().epochSecond
internal actual fun epoch(instant: String) = Instant.parse(instant).epochSecond
internal fun ByteArray.hex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
internal actual fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).hex()

internal actual fun platformClient() = HttpClient(OkHttp) {
    configureRestFs()
    engine { config { retryOnConnectionFailure(false) } }
}
