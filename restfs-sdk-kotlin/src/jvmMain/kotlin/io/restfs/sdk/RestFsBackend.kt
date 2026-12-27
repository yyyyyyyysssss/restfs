package io.restfs.sdk

import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.*

/** Trusted JVM backends only. The mobile client never needs an application secret. */
class RestFsBackend @JvmOverloads constructor(
    private val config: ClientConfig,
    private val appId: String,
    appSecret: String,
    publicEndpoint: String = config.endpoint,
) : AutoCloseable {
    private val publicBase = publicEndpoint.trimEnd('/').also {
        require(it.matches(Regex("""https?://[a-zA-Z0-9.\-:\[\]]+(/[a-zA-Z0-9._~/-]*)?""")))
    }
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val key = SecretKeySpec(Base64.getUrlDecoder().decode(appSecret).also {
        require(it.size == 32 && appId.matches(Regex("[a-zA-Z0-9_-]{1,64}")))
    }, "HmacSHA256")
    private fun encode(value: JsonObject) = encoder.encodeToString(value.toString().encodeToByteArray())
    private val header = encode(buildJsonObject { put("alg", "HS256"); put("typ", "JWT"); put("kid", appId) })

    private fun sign(type: String, audience: String, issued: Long, ttl: Int, claims: JsonObjectBuilder.() -> Unit): String {
        require(ttl in 1..(if (type == "DOWNLOAD") 604800 else 3600))
        val payload = buildJsonObject {
            put("iss", appId); put("type", type); put("aud", audience)
            put("iat", issued); put("exp", issued + ttl); claims()
        }
        val input = header + "." + encode(payload)
        val signature = Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(input.encodeToByteArray())
        return input + "." + encoder.encodeToString(signature)
    }

    val client = RestFsClient(config, Credentials {
        val issued = now()
        Credential(sign("APP", "restfs-api", issued, 3600) {}, issued + 3600)
    }, null, null)

    @JvmOverloads
    fun signedUrl(request: LinkRequest, seconds: Int = 1800): SignedLink {
        val issued = now()
        val token = sign("DOWNLOAD", "restfs-download", issued, seconds) {
            put("sub", request.fileId)
            put("scope", (request.thumbnail?.name ?: "*") + (request.format?.let { "-" + it.name } ?: ""))
        }
        return SignedLink(publicBase + "/api/v1/signed/" + token + request.query,
            Instant.ofEpochSecond(issued + seconds).toString())
    }

    @JvmOverloads
    fun createUploadGrant(
        subject: String, mode: UploadMode, maxSize: Long,
        grantId: String? = null, uploadId: String? = null, contentType: String? = null,
        visibility: FileVisibility = FileVisibility.PRIVATE, seconds: Int = 1800,
        space: String? = config.defaultSpace
    ): UploadGrant {
        val jti = grantId ?: UUID.randomUUID().toString()
        require(space == null || space.matches(Regex("[a-z][a-z0-9_-]{0,63}")))
        require(listOfNotNull(subject, jti).all { it.isNotBlank() && it.length <= 128 } && maxSize > 0)
        if (uploadId != null) { id(uploadId); require(mode == UploadMode.MULTIPART && grantId != null) }
        val issued = now()
        val token = sign("UPLOAD", "restfs-upload", issued, seconds) {
            put("sub", subject); put("jti", jti)
            space?.let { put("space", it) }
            put("mode", mode.name); put("maxSize", maxSize); put("visibility", visibility.name)
            uploadId?.let { put("uploadId", it) }; contentType?.let { put("contentType", it) }
        }
        return UploadGrant(token, jti, mode, maxSize, Instant.ofEpochSecond(issued + seconds).toString(), uploadId, visibility, space)
    }
    override fun close() = client.close()
}
