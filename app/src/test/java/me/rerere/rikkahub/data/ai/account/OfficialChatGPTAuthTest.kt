package me.rerere.rikkahub.data.ai.account

import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.OAuthCredential
import me.rerere.oauth.OAuthHttpClient
import me.rerere.rikkahub.utils.JsonInstant
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class OfficialChatGPTAuthTest {
    @Test
    fun `registration and refresh use public client and official resource`() {
        val pkce = OAuthHttpClient.Pkce("verifier", "challenge")
        val provider = ProviderSetting.ChatGPT(officialOAuth = true)
        val redirect = "http://127.0.0.1:12345/auth/callback"
        val request = OfficialChatGPTAuth.authorizationRequest(provider, pkce, "state", "nonce", "urn:uuid:host", redirect)
        assertEquals("dynamic_agent_client", request.clientId)
        assertEquals("https://auth.openai.com/api/accounts/authorize", request.authorizationEndpoint)
        assertEquals("RikkaHub", request.additionalParameters["agent_name_hint"])
        assertEquals("nonce", request.additionalParameters["nonce"])
        assertTrue(request.scope.orEmpty().contains("chatgpt.tokens.use.direct"))
        val registered = OfficialChatGPTAuth.issuedClientId(null, "oaiapp_test")
        assertThrows(OfficialChatGPTAuth.AuthError::class.java) { OfficialChatGPTAuth.issuedClientId(registered, "oaiapp_other") }
        assertThrows(OfficialChatGPTAuth.AuthError::class.java) { OfficialChatGPTAuth.issuedClientId(null, null) }
        val code = OfficialChatGPTAuth.exchangeRequest(registered, "code", "verifier", redirect)
        assertEquals(redirect, code.redirectUri)
        assertNull(code.clientSecret)
        assertEquals(listOf(OfficialChatGPTAuth.RESOURCE), code.resources)
        val cred = OAuthCredential("access", "refresh", clientId = registered, subject = "subject")
        val saved = provider.withCredential(cred) as ProviderSetting.ChatGPT
        assertEquals(registered, saved.registrationClientId)
        assertEquals("subject", saved.registrationSubject)
        val signedOut = saved.withCredential(null) as ProviderSetting.ChatGPT
        assertNull(signedOut.credential)
        assertEquals(registered, signedOut.registrationClientId)
        val returning = OfficialChatGPTAuth.authorizationRequest(signedOut, pkce, "state", "nonce", "urn:uuid:host", redirect)
        assertEquals(registered, returning.clientId)
        assertFalse("agent_name_hint" in returning.additionalParameters)
        val refresh = OfficialChatGPTAuth.refreshRequest(cred)
        assertEquals(registered, refresh.clientId)
        assertNull(refresh.scope)
        assertEquals(OAuthHttpClient.TokenEncoding.FORM, refresh.encoding)
    }

    @Test
    fun `identity requires valid signature issuer audience and nonce`() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val public = pair.public as RSAPublicKey
        val encoder = Base64.getUrlEncoder().withoutPadding()
        fun encode(bytes: ByteArray) = encoder.encodeToString(bytes)
        fun encodeText(s: String) = encode(s.toByteArray())
        val jwks = JsonInstant.parseToJsonElement(
            """{"keys":[{"kid":"test","kty":"RSA","alg":"RS256","n":"${encode(public.modulus.toByteArray())}","e":"${encode(public.publicExponent.toByteArray())}"}]}"""
        ).jsonObject
        val claims = """{"iss":"https://auth.openai.com","aud":"oaiapp_test","sub":"subject","nonce":"nonce","iat":1000,"exp":2000}"""
        fun sign(payload: String): String {
            val input = encodeText("""{"alg":"RS256","kid":"test"}""") + "." + encodeText(payload)
            val signature = Signature.getInstance("SHA256withRSA").apply {
                initSign(pair.private)
                update(input.toByteArray(Charsets.US_ASCII))
            }.sign()
            return input + "." + encode(signature)
        }
        val token = sign(claims)
        assertEquals("subject", OfficialChatGPTAuth.verifyIdentity(token, "oaiapp_test", "nonce", jwks, 1500).claimString("sub"))
        assertThrows(OfficialChatGPTAuth.AuthError::class.java) {
            OfficialChatGPTAuth.verifyIdentity(token, "oaiapp_other", "nonce", jwks, 1500)
        }
        assertThrows(OfficialChatGPTAuth.AuthError::class.java) {
            OfficialChatGPTAuth.verifyIdentity(token, "oaiapp_test", "wrong", jwks, 1500)
        }
        assertThrows(OfficialChatGPTAuth.AuthError::class.java) {
            OfficialChatGPTAuth.verifyIdentity(token, "oaiapp_test", "nonce", jwks, 3000)
        }
        assertThrows(OfficialChatGPTAuth.AuthError::class.java) {
            OfficialChatGPTAuth.verifyIdentity(token.substringBeforeLast('.') + "." + encode(ByteArray(256)),
                "oaiapp_test", "nonce", jwks, 1500)
        }
    }
}
