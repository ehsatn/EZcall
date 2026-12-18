package app.ezcall.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.StandardIntegrityManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit

/** All proofs are made off the main thread. The private key never leaves Android Keystore. */
internal object RelayProof {
    private const val KEY = "ezcall-link-v2"
    private const val PROJECT = 492768989638L
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(14, TimeUnit.SECONDS).build()
    private val json = "application/json".toMediaType()
    private fun b64(value: ByteArray) = Base64.encodeToString(value, Base64.NO_WRAP)
    private fun sha(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value)
    private fun post(host: String, path: String, data: JSONObject): JSONObject {
        val request = Request.Builder().url("https://$host/v2/$path")
            .post(data.toString().toRequestBody(json)).build()
        val call = http.newCall(request)
        if (path == "challenge") call.timeout().timeout(4, TimeUnit.SECONDS)
        return call.execute().use {
            if (it.code in 500..599) throw java.io.IOException("Issuer unavailable")
            check(it.code == 200)
            JSONObject(it.peekBody(2048).string())
        }
    }

    private fun generate(nonce: String) {
        val spec = KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setAttestationChallenge(nonce.toByteArray()).build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(spec)
            generateKeyPair()
        }
    }

    private fun play(context: Context, payload: ByteArray): String {
        val manager = IntegrityManagerFactory.createStandard(context)
        val provider = Tasks.await(manager.prepareIntegrityToken(
            StandardIntegrityManager.PrepareIntegrityTokenRequest.builder()
                .setCloudProjectNumber(PROJECT).build()), 8, TimeUnit.SECONDS)
        val requestHash = Base64.encodeToString(sha(payload), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return Tasks.await(provider.request(StandardIntegrityManager.StandardIntegrityTokenRequest.builder()
            .setRequestHash(requestHash).build()), 6, TimeUnit.SECONDS).token()
    }

    @Suppress("DEPRECATION")
    @Synchronized fun issue(context: Context, auth: String): JSONObject {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val old = store.getCertificate(KEY)?.publicKey?.encoded?.let { b64(sha(it)) }.orEmpty()
        var issuer = "signal.nian.trade"
        fun challenge(id: String): JSONObject {
            val data = JSONObject().put("id", id)
            // Only retry the challenge. A proof consumes its nonce even on rejection.
            for (host in listOf(issuer, "connect.nian.trade", "connect-backup.nian.trade").distinct()) {
                try {
                    val response = post(host, "challenge", data)
                    issuer = host
                    return response
                } catch (_: java.io.IOException) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                }
            }
            throw java.io.IOException("No verification route available")
        }
        var challenge = challenge(old)
        val known = challenge.getBoolean("known")
        if (!known) {
            // A new hardware attestation needs the server's fresh challenge embedded in the certificate.
            if (old.isNotEmpty()) challenge = challenge("")
            generate(challenge.getString("nonce"))
        }
        val nonce = challenge.getString("nonce")
        val key = store.getCertificate(KEY).publicKey.encoded
        val id = b64(sha(key))
        val payload = "ezcall/v2\n$nonce\n$id\n$auth".toByteArray()
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(store.getKey(KEY, null) as PrivateKey)
            update(payload)
            sign()
        }
        val body = JSONObject().put("auth", auth).put("platform", "android").put("pkg", context.packageName)
            .put("id", id).put("nonce", nonce).put("signature", b64(signature)).put("publicKey", b64(key))
        if (!known) {
            val certs = JSONArray()
            store.getCertificateChain(KEY).forEach { certs.put(b64(it.encoded)) }
            body.put("chain", certs)
            if (context.packageManager.getInstallerPackageName(context.packageName) == "com.android.vending")
                runCatching { play(context, payload) }.getOrNull()?.let { body.put("play", it) }
        }
        return post(issuer, "proof", body)
    }
}

internal object CallPath {
    data class Info(val route: String = "unknown", val vpn: Boolean = false, val rttMs: Int? = null)
    fun selected(stats: Map<String, Map<String, Any>>) = inspect(stats).route
    fun inspect(stats: Map<String, Map<String, Any>>): Info {
        val pairId = stats.values.firstNotNullOfOrNull { it["selectedCandidatePairId"] as? String }
        val pair = stats[pairId] ?: stats.values.singleOrNull {
            it["nominated"] == true && it["state"] == "succeeded" && it.containsKey("localCandidateId")
        } ?: return Info()
        val local = stats[pair["localCandidateId"] as? String]
        val vpn = local?.get("vpn") == true || local?.get("networkType") == "vpn"
        val rttMs = (pair["currentRoundTripTime"] as? Number)?.toDouble()
            ?.takeIf { it.isFinite() && it >= 0 && it < 3600 }
            ?.let { Math.round(it * 1000).toInt() }
        val types = listOf("localCandidateId", "remoteCandidateId").map {
            stats[pair[it] as? String]?.get("candidateType") as? String
        }
        val route = when {
            "relay" in types -> "turn"
            types.all { it in setOf("host","srflx","prflx") } -> "direct"
            else -> "unknown"
        }
        return Info(route, vpn, rttMs)
    }
}
