package dev.sof.messenger.core

import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec

/**
 * Отправка Google Push (FCM HTTP v1) прямо с устройства: JWT RS256 из service-account JSON,
 * обмен на access token, затем messages:send. Собственного сервера у SoF нет — только Google.
 * Только JDK API, поэтому класс тестируется и переиспользуется без Android.
 */
class FcmSender(serviceAccountJson: String) {

    private class Creds(val projectId: String, val clientEmail: String, val privateKeyPem: String)

    private val creds: Creds?

    @Volatile
    private var accessToken: String? = null

    @Volatile
    private var accessTokenExpiry: Long = 0

    init {
        var parsed: Creds? = null
        try {
            val json = Json.parse(serviceAccountJson).asObj()
            val projectId = json.str("project_id")
            val clientEmail = json.str("client_email")
            val privateKey = json.str("private_key")
            if (projectId.isNotEmpty() && clientEmail.isNotEmpty() && privateKey.contains("PRIVATE KEY")) {
                parsed = Creds(projectId, clientEmail, privateKey)
                Logx.i("push", "service account загружен ($clientEmail)")
            }
        } catch (e: Exception) {
            Logx.i("push", "service account не разобран: ${e.message}")
        }
        creds = parsed
    }

    fun isConfigured(): Boolean = creds != null

    /** Отправляет push-«стук». true — если FCM ответил 2xx. */
    fun sendKnock(deviceToken: String, data: Map<String, String>): Boolean {
        val credentials = creds ?: return false
        if (deviceToken.isBlank()) return false
        return try {
            val token = accessToken(credentials) ?: return false
            val payload = Json.write(
                mapOf(
                    "message" to mapOf(
                        "token" to deviceToken,
                        "data" to data,
                        "android" to mapOf("priority" to "high", "ttl" to "600s")
                    )
                )
            )
            val (code, body) = postJson(
                "https://fcm.googleapis.com/v1/projects/${credentials.projectId}/messages:send",
                payload,
                mapOf("Authorization" to "Bearer $token")
            )
            if (code !in 200..299) {
                Logx.i("push", "FCM $code: ${body.take(200)}")
                false
            } else {
                true
            }
        } catch (e: Exception) {
            Logx.i("push", "FCM исключение: ${e.message}")
            false
        }
    }

    private fun accessToken(credentials: Creds): String? {
        val cached = accessToken
        if (cached != null && System.currentTimeMillis() < accessTokenExpiry) return cached
        return try {
            val assertion = createJwt(credentials)
            val form = "grant_type=" + java.net.URLEncoder.encode(
                "urn:ietf:params:oauth:grant-type:jwt-bearer", "UTF-8"
            ) + "&assertion=" + java.net.URLEncoder.encode(assertion, "UTF-8")
            val (code, body) = post(
                "https://oauth2.googleapis.com/token",
                form,
                mapOf("Content-Type" to "application/x-www-form-urlencoded")
            )
            if (code !in 200..299) {
                Logx.i("push", "oauth $code: ${body.take(200)}")
                return null
            }
            val json = Json.parse(body).asObj()
            val token = json.str("access_token")
            val expiresIn = json.aLong("expires_in", 3600L)
            accessToken = token
            accessTokenExpiry = System.currentTimeMillis() + (maxOf(60L, expiresIn - 60L)) * 1000L
            token
        } catch (e: Exception) {
            Logx.i("push", "oauth исключение: ${e.message}")
            null
        }
    }

    private fun createJwt(credentials: Creds): String {
        val now = System.currentTimeMillis() / 1000
        val header = Json.write(mapOf("alg" to "RS256", "typ" to "JWT"))
        val claims = Json.write(
            mapOf(
                "iss" to credentials.clientEmail,
                "scope" to "https://www.googleapis.com/auth/firebase.messaging",
                "aud" to "https://oauth2.googleapis.com/token",
                "iat" to now,
                "exp" to now + 3600
            )
        )
        val signingInput = Crypto.b64Url(header.toByteArray(Charsets.UTF_8)) + "." +
            Crypto.b64Url(claims.toByteArray(Charsets.UTF_8))
        val key = rsaPrivateKey(credentials.privateKeyPem)
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(key)
            update(signingInput.toByteArray(Charsets.UTF_8))
            sign()
        }
        return signingInput + "." + Crypto.b64Url(signature)
    }

    private fun rsaPrivateKey(pem: String): java.security.PrivateKey {
        val body = pem
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace("\\n", "\n")
            .filter { !it.isWhitespace() }
        val der = java.util.Base64.getDecoder().decode(body)
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
    }

    private fun postJson(url: String, body: String, headers: Map<String, String>): Pair<Int, String> =
        post(url, body, headers + ("Content-Type" to "application/json; charset=utf-8"))

    private fun post(url: String, body: String, headers: Map<String, String>): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15000
            connection.readTimeout = 20000
            connection.doOutput = true
            headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            val bytes = body.toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return code to text
        } finally {
            connection.disconnect()
        }
    }
}
