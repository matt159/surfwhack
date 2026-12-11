package com.surfwhack.tv.data

import android.os.SystemClock

/**
 * Sources other than Redgifs are behind a fixed PIN. Entering it unlocks them for the rest of
 * this session, up to 30 minutes. A new session (app opened or brought back) starts on
 * Redgifs with the PIN needed again.
 */
class ProviderLock(private val prefs: Prefs) {
    private var unlockedAt = 0L

    val isUnlocked get() = unlockedAt != 0L && SystemClock.elapsedRealtime() - unlockedAt < UNLOCK_MS

    fun check(pin: String) = pin == PIN

    fun unlock() { unlockedAt = SystemClock.elapsedRealtime() }

    /** Whether [p]'s clips may be shown (e.g. in Favourites and History). Off sources never are. */
    fun canSee(p: ProviderId) = prefs.isProviderEnabled(p) && (!p.locked || prefs.provider == p || isUnlocked)

    /** New session: lock again and go back to Redgifs. True if anything was unlocked. */
    fun endSession(): Boolean {
        val hadAccess = unlockedAt != 0L || prefs.provider != ProviderId.REDGIFS
        unlockedAt = 0L
        if (prefs.provider != ProviderId.REDGIFS) prefs.provider = ProviderId.REDGIFS
        return hadAccess
    }

    companion object {
        const val PIN = "4288"
        private const val UNLOCK_MS = 30 * 60_000L
    }
}
