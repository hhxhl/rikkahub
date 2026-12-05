package me.rerere.rikkahub.data.ai.account

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderSetting
import me.rerere.common.http.await
import me.rerere.oauth.OAuthHttpClient
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.Signature
import java.security.MessageDigest
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.UUID

/** OpenAI's public-client dynamic registration flow for ChatGPT plan usage.
 * Separate from Codex OAuth. No client secret, no borrowed client ID. */
internal object OfficialChatGPTAuth {
    private const val ISSUER = "https://auth.openai.com"
    private const val AUTHORIZE = "$ISSUER/api/accounts/authorize"
    private const val TOKEN = "$ISSUER/api/accounts/oauth/token"
    private const val JWKS = "$ISSUER/.well-known/jwks.json"
    private const val DISCOVERY = "$ISSUER/.well-known/openid-configuration"
    const val RESOURCE = "https://api.openai.com/v1"
    const val DIRECT_SCOPE = "chatgpt.tokens.use.direct"
    private const val SCOPES = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
    private const val DYNAMIC_CLIENT = "dynamic_agent_client"

    class AuthError(message: String) : IllegalStateException(message)

    @Synchronized
    fun hostId(context: Context): String {
        val file = AtomicFile(File(context.noBackupFilesDir, "chatgpt-official-host-id"))
        val existing = runCatching { file.readFully().decodeToString().trim() }.getOrNull()
        if (existing != null && existing.startsWith("urn:uuid:")) {
            val id = runCatching { UUID.fromString(existing.removePrefix("urn:uuid:")) }.getOrNull()
            if (id != null && id.version() == 4) return existing
        }
        val value = "urn:uuid:" + UUID.randomUUID().toString()
        val out = file.startWrite()
        try {
            out.write(value.toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        return value
    }

    fun authorizationRequest(
        provider: ProviderSetting.ChatGPT,
        pkce: OAuthHttpClient.Pkce,
        state: String,
        nonce: String,
        hostId: String,
        redirectUri: String,
    ): OAuthHttpClient.AuthorizationRequest {
        val registered = provider.registrationClientId
        if (registered != null) issuedClientId(registered, null)
        return OAuthHttpClient.AuthorizationRequest(
            authorizationEndpoint = AUTHORIZE,
            clientId = registered ?: DYNAMIC_CLIENT,
            redirectUri = redirectUri,
            pkce = pkce,
            state = state,
            scope = SCOPES,
            resources = listOf(RESOURCE),
            additionalParameters = buildMap {
                put("nonce", nonce)
                put("ext_agent_host_id", hostId)
                if (registered == null) put("agent_name_hint", "RikkaHub")
                else {
                    provider.credential?.idToken?.let { put("id_token_hint", it) }
                    provider.registrationEmail?.let { put("login_hint", it) }
                    if (provider.credential?.let { DIRECT_SCOPE !in it.scopes || "resource.invoke" !in it.scopes } == true) {
                        put("prompt", "consent")
                    }
                }
            },
        )
    }

    fun issuedClientId(previous: String?, returned: String?): String {
        val id = previous ?: returned ?: throw AuthError("No issued OAuth client ID returned.")
        if (!id.startsWith("oaiapp_") || id.length <= "oaiapp_".length ||
            (previous != null && returned != null && previous != returned)
        ) throw AuthError("OAuth client registration did not match.")
        return id
    }

    fun exchangeRequest(clientId: String, code: String, verifier: String, redirectUri: String) =
        OAuthHttpClient.AuthorizationCodeTokenRequest(
            tokenEndpoint = TOKEN,
            clientId = issuedClientId(clientId, null),
            code = code,
            codeVerifier = verifier,
            redirectUri = redirectUri,
            resources = listOf(RESOURCE),
        )

    fun refreshRequest(credential: OAuthCredential) = OAuthHttpClient.RefreshTokenRequest(
        tokenEndpoint = TOKEN,
        clientId = issuedClientId(credential.clientId, null),
        refreshToken = credential.refreshToken ?: throw AuthError("Sign in again."),
        resources = listOf(RESOURCE),
    )

    suspend fun validateSignIn(
        http: OkHttpClient,
        token: OAuthHttpClient.TokenResponse,
        clientId: String,
        nonce: String,
        expectedSubject: String?,
    ): OAuthCredential {
        val idToken = token.idToken ?: throw AuthError("No verifiable ID token returned.")
        val identity = verifyIdentity(idToken, clientId, nonce, fetchJson(http, JWKS))
        val subject = identity.claimString("sub") ?: throw AuthError("ID token has no subject.")
        if (expectedSubject != null && expectedSubject != subject) {
            throw AuthError("This registration belongs to a different account. Add another provider to use it.")
        }
        return credential(token, clientId, subject, identity.claimString("email"), null)
    }

    suspend fun refresh(
        http: OkHttpClient,
        oauth: OAuthHttpClient,
        previous: OAuthCredential,
    ): OAuthCredential {
        val clientId = issuedClientId(previous.clientId, null)
        val subject = previous.subject ?: throw AuthError("Sign in again.")
        val token = oauth.refreshToken(refreshRequest(previous))
        val identity = token.idToken?.let {
            verifyIdentity(it, clientId, null, fetchJson(http, JWKS)).also { claims ->
                if (claims.claimString("sub") != subject) throw AuthError("Refreshed account did not match.")
            }
        }
        return credential(token, clientId, subject, identity?.claimString("email") ?: previous.email, previous)
    }

    private fun credential(
        token: OAuthHttpClient.TokenResponse,
        clientId: String,
        subject: String,
        email: String?,
        previous: OAuthCredential?,
    ): OAuthCredential {
        if (!token.tokenType.equals("Bearer", ignoreCase = true) || token.accessToken.isBlank()) {
            throw AuthError("Invalid token response.")
        }
        val scopes = token.scope?.split(Regex("\\s+"))?.filter { it.isNotBlank() }?.toSet()
            ?: previous?.scopes.orEmpty()
        val expiresAt = token.expiresAtMillis(decodeJwtPayload(token.accessToken), System.currentTimeMillis())
        if (expiresAt <= System.currentTimeMillis()) throw AuthError("Token expiry is invalid.")
        return OAuthCredential(
            accessToken = token.accessToken,
            refreshToken = token.refreshToken ?: previous?.refreshToken,
            expiresAt = expiresAt,
            email = email,
            clientId = clientId,
            subject = subject,
            idToken = token.idToken ?: previous?.idToken,
            scopes = scopes,
        )
    }

    /** Verify the signed identity, not just an untrusted JWT payload. Only RS256 is accepted. */
    fun verifyIdentity(
        jwt: String,
        clientId: String,
        nonce: String?,
        jwks: JsonObject,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): JsonObject {
        try {
            val parts = jwt.split('.')
            require(parts.size == 3)
            val decoder = Base64.getUrlDecoder()
            fun obj(part: String) = JsonInstant.parseToJsonElement(decoder.decode(part).decodeToString()).jsonObject
            val header = obj(parts[0])
            require(header.claimString("alg") == "RS256")
            val kid = requireNotNull(header.claimString("kid"))
            val keys = (jwks["keys"] as? JsonArray).orEmpty()
            val jwk = keys.mapNotNull { it as? JsonObject }.single {
                it.claimString("kid") == kid && it.claimString("kty") == "RSA" &&
                    (it.claimString("alg") == null || it.claimString("alg") == "RS256") &&
                    (it.claimString("use") == null || it.claimString("use") == "sig")
            }
            val modulus = BigInteger(1, decoder.decode(requireNotNull(jwk.claimString("n"))))
            val exponent = BigInteger(1, decoder.decode(requireNotNull(jwk.claimString("e"))))
            require(modulus.bitLength() >= 2048)
            val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent))
            val signature = Signature.getInstance("SHA256withRSA")
            signature.initVerify(publicKey)
            signature.update((parts[0] + "." + parts[1]).toByteArray(Charsets.US_ASCII))
            require(signature.verify(decoder.decode(parts[2])))
            val claims = obj(parts[1])
            require(claims.claimString("iss") == ISSUER)
            val audience = when (val aud = claims["aud"]) {
                is JsonPrimitive -> listOfNotNull(aud.contentOrNull)
                is JsonArray -> aud.map { it.jsonPrimitive.content }
                else -> emptyList()
            }
            require(clientId in audience)
            if (audience.size > 1 || claims["azp"] != null) require(claims.claimString("azp") == clientId)
            require(requireNotNull(claims.claimLong("exp")) > nowSeconds - 5)
            require(requireNotNull(claims.claimLong("iat")) <= nowSeconds + 5)
            claims.claimLong("nbf")?.let { require(it <= nowSeconds + 5) }
            require(claims.claimString("sub") != null)
            if (nonce != null) require(MessageDigest.isEqual(
                nonce.toByteArray(), requireNotNull(claims.claimString("nonce")).toByteArray()
            ))
            return claims
        } catch (_: Exception) {
            throw AuthError("ChatGPT ID token verification failed.")
        }
    }

    private suspend fun fetchJson(http: OkHttpClient, url: String): JsonObject {
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        return http.newCall(request).await().use { response ->
            if (!response.isSuccessful) throw AuthError("OpenAI identity service is unavailable.")
            JsonInstant.parseToJsonElement(response.body.string()).jsonObject
        }
    }

    suspend fun revoke(http: OkHttpClient, credential: OAuthCredential): Boolean {
        val refresh = credential.refreshToken ?: return false
        val discovery = fetchJson(http, DISCOVERY)
        if (discovery.claimString("issuer") != ISSUER) return false
        val endpoint = discovery.claimString("revocation_endpoint")?.toHttpUrlOrNull() ?: return false
        if (!endpoint.isHttps || endpoint.host != "auth.openai.com" || endpoint.port != 443 ||
            endpoint.username.isNotEmpty() || endpoint.password.isNotEmpty()) return false
        val request = Request.Builder().url(endpoint).post(FormBody.Builder()
            .add("token", refresh).add("token_type_hint", "refresh_token")
            .add("client_id", issuedClientId(credential.clientId, null)).build()).build()
        repeat(2) { attempt ->
            val status = try {
                http.newCall(request).await().use { it.code }
            } catch (e: java.io.IOException) { 503 }
            if (status == 200) return true
            if (status < 500) return false
            if (attempt == 0) delay(500)
        }
        return false
    }
}
