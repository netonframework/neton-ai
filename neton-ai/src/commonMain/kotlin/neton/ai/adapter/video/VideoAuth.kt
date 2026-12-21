package neton.ai.adapter.video

import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.serialization.json.*
import neton.security.crypto.HmacSha256
import neton.security.digest.Sha256

/** Never store derived credentials on a task. Sign the final serialized body on each attempt. */
internal object VideoAuth {
    private fun pair(key: String): Pair<String,String> {
        val parts = key.split('|').map { it.trim() }
        require(parts.size == 2 && parts[0].matches(Regex("[a-zA-Z0-9_.-]+")) && parts[1].isNotBlank())
        return parts[0] to parts[1]
    }

    fun kling(key: String, now: Long = Clock.System.now().epochSeconds): String {
        if ('|' !in key) return key
        val (ak, sk) = pair(key)
        fun encode(bytes: ByteArray) = Base64.UrlSafe.encode(bytes).trimEnd('=')
        val claims = buildJsonObject {
            put("iss", ak)
            put("exp", now + 1800)
            put("nbf", now - 5)
        }
        val header = encode("""{"alg":"HS256","typ":"JWT"}""".encodeToByteArray())
        val input = header + "." + encode(claims.toString().encodeToByteArray())
        return input + "." + encode(HmacSha256.sign(sk.encodeToByteArray(), input.encodeToByteArray()))
    }

    fun jimeng(key: String, base: String, query: String, body: String, now: Instant = Clock.System.now()): Map<String,String> {
        val (ak, sk) = pair(key)
        val host = base.substringAfter("://")
        require(host.isNotEmpty() && host.none { it in "/?#@" })
        val date = now.toString().take(19).replace("-", "").replace(":", "") + "Z"
        val day = date.take(8)
        val hash = Sha256.hex(body)
        val signed = "content-type;host;x-content-sha256;x-date"
        val headers = "content-type:application/json\nhost:$host\nx-content-sha256:$hash\nx-date:$date\n"
        val canonical = "POST\n/\n$query\n$headers\n$signed\n$hash"
        val scope = "$day/cn-north-1/cv/request"
        val input = "HMAC-SHA256\n$date\n$scope\n" + Sha256.hex(canonical)
        val secret = scope.split('/').fold(sk.encodeToByteArray()) { acc, part ->
            HmacSha256.sign(acc, part.encodeToByteArray())
        }
        val signature = HmacSha256.signHex(secret, input.encodeToByteArray())
        return mapOf("X-Date" to date, "X-Content-Sha256" to hash, "Content-Type" to "application/json",
            "Authorization" to "HMAC-SHA256 Credential=$ak/$scope, SignedHeaders=$signed, Signature=$signature")
    }
}
