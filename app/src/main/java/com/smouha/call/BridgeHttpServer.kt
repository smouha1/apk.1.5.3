package com.smouha.call

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

class BridgeHttpServer(
    private val context: Context,
    private val prefs: Prefs,
    private val pairing: PairingManager,
    port: Int = Prefs.PORT
) : NanoHTTPD("0.0.0.0", port) {

    private val rng = SecureRandom()
    private val pairAttempts = ConcurrentHashMap<String, AttemptBucket>()

    private data class AttemptBucket(var count: Int, var windowStartMs: Long)

    override fun serve(session: IHTTPSession): Response {
        val origin = session.headers["origin"] ?: session.headers["Origin"]
        if (session.method == Method.OPTIONS) {
            return cors(newFixedLengthResponse(Response.Status.NO_CONTENT, MIME_PLAINTEXT, ""), origin)
        }

        val uri = session.uri ?: "/"
        val resp = try {
            when {
                uri == "/v1/health" && session.method == Method.GET -> handleHealth()
                uri == "/v1/info" && session.method == Method.GET -> handleInfo()
                uri == "/v1/pair" && session.method == Method.POST -> handlePair(session)
                uri == "/v1/call" && session.method == Method.POST -> handleCall(session)
                uri == "/v1/whatsapp" && session.method == Method.POST -> handleWhatsapp(session)
                uri == "/v1/activity" && session.method == Method.GET -> handleActivity(session)
                else -> jsonError(Response.Status.NOT_FOUND, "not_found")
            }
        } catch (_: Exception) {
            jsonError(Response.Status.INTERNAL_ERROR, "internal_error")
        }
        return cors(resp, origin)
    }

    private fun handleHealth(): Response {
        val body = JSONObject()
            .put("ok", true)
            .put("app", "smouha-call")
            .put("version", Prefs.VERSION)
            .put("brand", Prefs.BRAND_TAG)
            .put("deviceId", prefs.deviceId)
            .put("name", prefs.deviceName)
            .put("paired", prefs.hasPairedSession())
            .put("pairedCount", prefs.sessionTokens().size)
            .put("fastPairOpen", pairing.hostPairWindowOpen())
            .put("ip", NetworkUtils.localIpv4() ?: "")
            .put("quickCode", NetworkUtils.quickCode() ?: "")
            .put("port", Prefs.PORT)
        return jsonOk(body)
    }

    private fun handleInfo(): Response {
        val ip = NetworkUtils.localIpv4() ?: ""
        val windowOpen = pairing.hostPairWindowOpen()
        val body = JSONObject()
            .put("ok", true)
            .put("app", "smouha-call")
            .put("version", Prefs.VERSION)
            .put("brand", Prefs.BRAND_TAG)
            .put("deviceId", prefs.deviceId)
            .put("name", prefs.deviceName)
            .put("paired", prefs.hasPairedSession())
            .put("pairedCount", prefs.sessionTokens().size)
            .put("fastPairOpen", windowOpen)
            .put("fastPairSec", pairing.hostPairRemainingSec())
            .put("ip", ip)
            .put("quickCode", NetworkUtils.quickCode(ip) ?: "")
            .put("port", Prefs.PORT)
        val pcReady = pairing.pcOfferReady()
        body.put("pcOfferReady", pcReady)
        if (pcReady) {
            pairing.pcOfferHint()?.let { body.put("pcOfferHint", it) }
        }
        if (windowOpen) {
            body.put("pairOfferSecret", pairing.currentOffer().secret)
        }
        return jsonOk(body)
    }

    private fun handlePair(session: IHTTPSession): Response {
        val remoteIp = session.remoteIpAddress ?: "unknown"
        if (isRateLimited(remoteIp)) {
            val retrySec = 20
            val resp = jsonResponse(
                Response.Status.TOO_MANY_REQUESTS,
                JSONObject().put("ok", false).put("error", "too_many_pair_attempts").put("retryAfterSec", retrySec)
            )
            resp.addHeader("Retry-After", retrySec.toString())
            return resp
        }

        val json = readJsonBody(session) ?: return jsonError(Response.Status.BAD_REQUEST, "invalid_json")
        val secret = json.optString("secret", "")
        if (!pairing.validateAndConsume(secret)) {
            recordFailedAttempt(remoteIp)
            return jsonError(Response.Status.UNAUTHORIZED, "invalid_or_expired_pair_secret")
        }

        clearFailedAttempts(remoteIp)
        val token = randomHex(24)
        prefs.addSessionToken(token)
        ActivityLog.add(context, "pair", "PC", true, "Paired via secure LAN handshake")
        BridgeState.notifyUi()

        val body = JSONObject()
            .put("ok", true)
            .put("token", token)
            .put("deviceId", prefs.deviceId)
            .put("name", prefs.deviceName)
            .put("version", Prefs.VERSION)
        return jsonOk(body)
    }

    private fun handleCall(session: IHTTPSession): Response {
        if (!authorize(session)) return jsonError(Response.Status.UNAUTHORIZED, "unauthorized")
        val json = readJsonBody(session) ?: return jsonError(Response.Status.BAD_REQUEST, "invalid_json")
        val phone = json.optString("phone", "")
        val (ok, detail) = CallExecutor.placeCall(context, phone)
        ActivityLog.add(context, "call", phone.ifBlank { "—" }, ok, detail)
        BridgeState.notifyUi()
        val body = JSONObject().put("ok", ok).put("detail", detail)
        return if (ok) jsonOk(body) else jsonResponse(Response.Status.BAD_REQUEST, body)
    }

    private fun handleWhatsapp(session: IHTTPSession): Response {
        if (!authorize(session)) return jsonError(Response.Status.UNAUTHORIZED, "unauthorized")
        val json = readJsonBody(session) ?: return jsonError(Response.Status.BAD_REQUEST, "invalid_json")
        val phone = json.optString("phone", "")
        val (ok, detail) = CallExecutor.openWhatsApp(context, phone)
        ActivityLog.add(context, "whatsapp", phone.ifBlank { "—" }, ok, detail)
        BridgeState.notifyUi()
        val body = JSONObject().put("ok", ok).put("detail", detail)
        return if (ok) jsonOk(body) else jsonResponse(Response.Status.BAD_REQUEST, body)
    }

    private fun handleActivity(session: IHTTPSession): Response {
        if (!authorize(session)) return jsonError(Response.Status.UNAUTHORIZED, "unauthorized")
        val entries = ActivityLog.list(context)
        val arr = org.json.JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject()
                    .put("ts", e.ts)
                    .put("kind", e.kind)
                    .put("phone", e.phone)
                    .put("ok", e.ok)
                    .put("detail", e.detail)
            )
        }
        return jsonOk(JSONObject().put("ok", true).put("entries", arr))
    }

    private fun authorize(session: IHTTPSession): Boolean {
        val tokens = prefs.sessionTokens()
        if (tokens.isEmpty()) return false
        val header = session.headers["authorization"] ?: session.headers["Authorization"] ?: return false
        val provided = if (header.startsWith("Bearer ", ignoreCase = true)) {
            header.substring(7).trim()
        } else {
            return false
        }
        if (provided.isEmpty()) return false
        val providedBytes = provided.toByteArray(StandardCharsets.UTF_8)
        for (expected in tokens) {
            if (MessageDigest.isEqual(expected.toByteArray(StandardCharsets.UTF_8), providedBytes)) {
                return true
            }
        }
        return false
    }

    private fun isRateLimited(ip: String): Boolean {
        val now = System.currentTimeMillis()
        val bucket = pairAttempts[ip] ?: return false
        if (now - bucket.windowStartMs > PAIR_WINDOW_MS) {
            pairAttempts.remove(ip)
            return false
        }
        return bucket.count >= MAX_PAIR_ATTEMPTS
    }

    private fun recordFailedAttempt(ip: String) {
        val now = System.currentTimeMillis()
        pairAttempts.compute(ip) { _, cur ->
            if (cur == null || now - cur.windowStartMs > PAIR_WINDOW_MS) {
                AttemptBucket(1, now)
            } else {
                cur.count += 1
                cur
            }
        }
    }

    private fun clearFailedAttempts(ip: String) {
        pairAttempts.remove(ip)
    }

    private fun readJsonBody(session: IHTTPSession): JSONObject? {
        return try {
            val files = HashMap<String, String>()
            session.parseBody(files)
            val raw = files["postData"] ?: ""
            if (raw.isBlank()) null else JSONObject(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        rng.nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it) }
    }

    private fun jsonOk(obj: JSONObject): Response = jsonResponse(Response.Status.OK, obj)

    private fun jsonError(status: Response.Status, error: String): Response =
        jsonResponse(status, JSONObject().put("ok", false).put("error", error))

    private fun jsonResponse(status: Response.Status, obj: JSONObject): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", obj.toString())

    private fun isAllowedOrigin(origin: String?): Boolean {
        if (origin.isNullOrBlank()) return false
        val lower = origin.lowercase()
        return lower.startsWith("chrome-extension://") ||
            lower.startsWith("moz-extension://") ||
            lower.startsWith("http://localhost") ||
            lower.startsWith("http://127.0.0.1") ||
            lower.startsWith("https://localhost")
    }

    private fun cors(r: Response, origin: String?): Response {
        if (isAllowedOrigin(origin)) {
            r.addHeader("Access-Control-Allow-Origin", origin)
            r.addHeader("Vary", "Origin")
        }
        r.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        r.addHeader("Access-Control-Allow-Headers", "Content-Type, Authorization")
        r.addHeader("Access-Control-Max-Age", "86400")
        return r
    }

    companion object {
        private const val PAIR_WINDOW_MS = 60_000L
        private const val MAX_PAIR_ATTEMPTS = 12
    }
}
