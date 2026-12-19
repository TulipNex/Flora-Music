package com.example.lyrics.sources

import android.content.Context
import com.example.domain.model.Song
import com.example.online.YouTubeMusicClient
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Multi-source lyrics with ytm-rs-style variant priority.
 *
 * [fetch] asks every provider in parallel, keeps only variants that really
 * have usable lyrics for the song, and returns them in priority order:
 * the listener's custom order when set, otherwise [LyricsVariant]
 * declaration order (per syllable > per word > per line > plain).
 * Disabled variants are left out. [choose] applies the per-song pin.
 *
 * Preferences live in the existing "flora_prefs" file:
 * - `lyrics_source_order`: CSV of variant names, highest priority first
 * - `lyrics_source_disabled`: CSV of variant names switched off
 * - `lyrics_pin_<songKey>`: variant name pinned for one song
 */
class LyricsSourceManager(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("flora_prefs", Context.MODE_PRIVATE)

    private val providers: List<VariantLyricsProvider> = listOf(
        BetterLyricsVariantProvider(),
        UnisonProvider(),
        BinimumProvider(),
        LrcLibProvider(),
        KuGouProvider(),
        YouTubePlainProvider()
    )

    /** Stable key for pins: videoId for online songs, local id otherwise. */
    fun songKey(song: Song): String =
        if (YouTubeMusicClient.isOnline(song)) YouTubeMusicClient.videoIdOf(song)
        else song.id.toString()

    /**
     * All usable variants for [song], highest priority first.
     * Empty when no provider has lyrics (or all are disabled).
     */
    suspend fun fetch(song: Song): List<LyricsSourceResult> {
        val disabled = disabledVariants()
        val results = coroutineScope {
            providers.map { provider ->
                async {
                    try {
                        // One slow provider must not hold up all lyrics.
                        kotlinx.coroutines.withTimeoutOrNull(12_000) {
                            provider.fetch(song)
                        } ?: emptyList()
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }
        val order = effectiveOrder()
        return results
            .filter { it.usable && it.variant !in disabled }
            .distinctBy { it.variant }
            .sortedBy { order.indexOf(it.variant) }
    }

    /** The variant to show: the song's pin when available, else the top. */
    fun choose(results: List<LyricsSourceResult>, songKey: String): LyricsSourceResult? {
        if (results.isEmpty()) return null
        val pin = pinnedVariant(songKey)
        return results.firstOrNull { it.variant == pin } ?: results.first()
    }

    fun pinnedVariant(songKey: String): LyricsVariant? =
        prefs.getString(pinKey(songKey), null)?.let { LyricsVariant.fromName(it) }

    /** Pin [variant] for one song; null clears the pin. */
    fun setPin(songKey: String, variant: LyricsVariant?) {
        prefs.edit().apply {
            if (variant == null) remove(pinKey(songKey))
            else {
                putString(pinKey(songKey), variant.name)
                // A fresh pin gets an immediate attempt, not the
                // leftover backoff of an earlier identical pin.
                remove(pinAttemptKey(songKey, variant))
            }
        }.apply()
    }

    /**
     * When a fetch last ran for [songKey] without producing its pinned
     * variant. Without this, a pin whose variant a song simply does not
     * have (or that is disabled) made every play re-ask every provider:
     * the cache never matches the pin, so it always "needs refetch".
     */
    fun pinAttemptAt(songKey: String, variant: LyricsVariant): Long =
        prefs.getLong(pinAttemptKey(songKey, variant), 0L)

    fun markPinAttempt(songKey: String, variant: LyricsVariant) {
        prefs.edit()
            .putLong(pinAttemptKey(songKey, variant), System.currentTimeMillis())
            .apply()
    }

    /** Custom priority order; variants not listed keep default order after. */
    fun setOrder(order: List<LyricsVariant>) {
        prefs.edit()
            .putString(KEY_ORDER, order.joinToString(",") { it.name })
            .apply()
    }

    fun setEnabled(variant: LyricsVariant, enabled: Boolean) {
        val disabled = disabledVariants().toMutableSet()
        if (enabled) disabled.remove(variant) else disabled.add(variant)
        prefs.edit()
            .putString(KEY_DISABLED, disabled.joinToString(",") { it.name })
            .apply()
    }

    fun isEnabled(variant: LyricsVariant): Boolean = variant !in disabledVariants()

    /** Full variant order currently in effect, highest priority first. */
    fun effectiveOrder(): List<LyricsVariant> {
        val custom = prefs.getString(KEY_ORDER, null)
            ?.split(",")
            ?.mapNotNull { LyricsVariant.fromName(it.trim()) }
            ?.distinct()
            .orEmpty()
        return custom + LyricsVariant.entries.filter { it !in custom }
    }

    private fun disabledVariants(): Set<LyricsVariant> =
        prefs.getString(KEY_DISABLED, null)
            ?.split(",")
            ?.mapNotNull { LyricsVariant.fromName(it.trim()) }
            ?.toSet()
            .orEmpty()

    private fun pinKey(songKey: String) = "lyrics_pin_$songKey"

    private fun pinAttemptKey(songKey: String, variant: LyricsVariant) =
        "lyrics_pin_attempt_${songKey}_${variant.name}"

    private companion object {
        const val KEY_ORDER = "lyrics_source_order"
        const val KEY_DISABLED = "lyrics_source_disabled"
    }
}
