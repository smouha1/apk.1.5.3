package com.smouha.call

import android.content.Context
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

data class PairOffer(val secret: String, val expMs: Long)

/**
 * Hardened pairing manager:
 * - Never accepts arbitrary secrets even when fast-pair window is open.
 * - Requires constant-time match against either a PC-scanned offer (pendingPcSecret)
 *   or the phone's active QR/JSON offer (currentOffer.secret).
 */
class PairingManager(private val prefs: Prefs) {
    private val rng = SecureRandom()
    private var current: PairOffer? = null
    private var pendingPcSecret: String? = null
    private var pendingPcExp: Long = 0L
    private var hostPairUntilMs: Long = 0L

    @Synchronized
    fun currentOffer(): PairOffer {
        val now = System.currentTimeMillis()
        val cur = current
        if (cur != null && cur.expMs > now + 30_000L) {
            return cur
        }
        val next = PairOffer(randomCode(12), now + TTL_MS)
        current = next
        return next
    }

    @Synchronized
    fun rotateOffer(): PairOffer {
        val next = PairOffer(randomCode(12), System.currentTimeMillis() + TTL_MS)
        current = next
        return next
    }

    /** Called when user scans PC's QR code — accepts that exact secret for 2 minutes. */
    @Synchronized
    fun acceptPcOffer(secret: String, expMs: Long) {
        val s = secret.trim()
        if (s.length < 4) return
        val now = System.currentTimeMillis()
        val cap = now + 2 * 60_000L
        pendingPcSecret = s
        pendingPcExp = if (expMs > now && expMs < cap) expMs else cap
        hostPairUntilMs = pendingPcExp
    }

    /** Called when user taps "Fast Pair Window" on the phone UI (2-minute window). */
    @Synchronized
    fun openHostPairWindow(durationMs: Long = 2 * 60_000L): Long {
        val now = System.currentTimeMillis()
        val until = now + durationMs.coerceIn(30_000L, 5 * 60_000L)
        if (until > hostPairUntilMs) hostPairUntilMs = until
        rotateOffer()
        return hostPairUntilMs
    }

    @Synchronized
    fun hostPairRemainingSec(): Int {
        val rem = hostPairUntilMs - System.currentTimeMillis()
        return if (rem > 0L) ((rem + 999L) / 1000L).toInt() else 0
    }

    @Synchronized
    fun hostPairWindowOpen(): Boolean {
        return System.currentTimeMillis() < hostPairUntilMs
    }

    @Synchronized
    fun pcOfferReady(): Boolean {
        val pc = pendingPcSecret ?: return false
        return pc.isNotEmpty() && System.currentTimeMillis() < pendingPcExp
    }

    /** Safe non-reversible 8-char SHA-256 prefix of pendingPcSecret so PC knows QR scan succeeded without exposing secret. */
    @Synchronized
    fun pcOfferHint(): String? {
        val pc = pendingPcSecret ?: return null
        if (pc.isEmpty() || System.currentTimeMillis() >= pendingPcExp) return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(pc.toByteArray(StandardCharsets.UTF_8))
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }

    @Synchronized
    fun validateAndConsume(secret: String): Boolean {
        val s = secret.trim()
        if (s.length < 4) return false
        val now = System.currentTimeMillis()

        // 1. Check PC-scanned QR secret (valid for 2 min)
        val pc = pendingPcSecret
        if (pc != null && now < pendingPcExp && constantTimeEquals(pc, s)) {
            pendingPcSecret = null
            pendingPcExp = 0L
            hostPairUntilMs = 0L
            return true
        }

        // 2. Check active phone QR / JSON offer secret
        val cur = current
        if (cur != null && now < cur.expMs && constantTimeEquals(cur.secret, s)) {
            current = null
            hostPairUntilMs = 0L
            return true
        }

        return false
    }

    @Synchronized
    fun clearPending() {
        current = null
        pendingPcSecret = null
        pendingPcExp = 0L
        hostPairUntilMs = 0L
    }

    fun buildPayloadJson(localIp: String?): String {
        val offer = currentOffer()
        return JSONObject()
            .put("type", "smouha-call-pair")
            .put("v", 2)
            .put("deviceId", prefs.deviceId)
            .put("name", prefs.deviceName)
            .put("ip", localIp ?: "")
            .put("port", Prefs.PORT)
            .put("secret", offer.secret)
            .put("exp", offer.expMs)
            .toString()
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private fun randomCode(len: Int): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val sb = StringBuilder(len)
        for (i in 0 until len) {
            sb.append(chars[rng.nextInt(chars.length)])
        }
        return sb.toString()
    }

    companion object {
        private const val TTL_MS = 10 * 60_000L
    }
}
