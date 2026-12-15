package com.prism.music.data.soundproof

import kotlinx.serialization.Serializable
import kotlin.math.abs

@Serializable
data class SoundProofStatus(
    val humanVotes: Int = 0,
    val aiVotes: Int = 0,
    val score: Int = 0,
    val verified: Boolean = false,
    val myVote: String? = null,
    val platform: String = "music",
) {
    val rawTotal: Int get() = humanVotes + aiVotes
}

enum class VerdictLabel { AI, HUMAN, TIE, UNKNOWN }

enum class LocalOverride { NONE, WHITELIST, BLACKLIST }

enum class SoundProofSurface { AUTOPLAY, MIXES, QUICK_PICKS, SMART_DOWNLOADS }

data class SoundProofVerdict(
    val isEmpty: Boolean,
    val humanPct: Int,
    val aiPct: Int,
    val tugPct: Int,
    val confidencePct: Int,
    val isAi: Boolean,
    val isLean: Boolean,
    val verified: Boolean,
    val label: VerdictLabel,
) {
    companion object {
        fun compute(status: SoundProofStatus): SoundProofVerdict {
            val effAi: Long
            val effHuman: Long
            if (status.verified) {
                if (status.aiVotes > status.humanVotes) {
                    effAi = 10_000_000L
                    effHuman = status.humanVotes.toLong()
                } else {
                    effHuman = 10_000_000L
                    effAi = status.aiVotes.toLong()
                }
            } else {
                effAi = status.aiVotes.toLong()
                effHuman = status.humanVotes.toLong()
            }
            val total = effHuman + effAi
            if (total == 0L) {
                return SoundProofVerdict(
                    isEmpty = true,
                    humanPct = 0,
                    aiPct = 0,
                    tugPct = 0,
                    confidencePct = 0,
                    isAi = false,
                    isLean = false,
                    verified = status.verified,
                    label = VerdictLabel.UNKNOWN,
                )
            }
            val humanPct = Math.round((effHuman.toDouble() / total) * 100.0).toInt()
            val aiPct = 100 - humanPct
            val tugPct = Math.round((abs(effAi - effHuman).toDouble() / total) * 100.0).toInt()
            val isAi = effAi > effHuman
            val confidencePct = Math.round((maxOf(effAi, effHuman).toDouble() / total) * 100.0).toInt()
            val isLean = !status.verified && (confidencePct < 75 || status.rawTotal <= 5)
            val label = when {
                effAi > effHuman -> VerdictLabel.AI
                effHuman > effAi -> VerdictLabel.HUMAN
                else -> VerdictLabel.TIE
            }
            return SoundProofVerdict(
                isEmpty = false,
                humanPct = humanPct,
                aiPct = aiPct,
                tugPct = tugPct,
                confidencePct = confidencePct,
                isAi = isAi,
                isLean = isLean,
                verified = status.verified,
                label = label,
            )
        }
    }
}

private val SLUG_REGEX = Regex("[^a-z0-9]+")

fun normalizeArtistKey(name: String): String = name.lowercase().trim()

fun normalizeArtistSlug(name: String): String = name.lowercase().trim().replace(SLUG_REGEX, "-").trim('-')

fun shouldBlockArtist(
    status: SoundProofStatus?,
    override: LocalOverride,
    cutoffPercent: Int,
    minVotes: Int,
): Boolean {
    when (override) {
        LocalOverride.WHITELIST -> return false
        LocalOverride.BLACKLIST -> return true
        LocalOverride.NONE -> Unit
    }
    if (status == null) return false
    if (cutoffPercent > 100) return false
    val verdict = SoundProofVerdict.compute(status)
    if (!verdict.isAi) return false
    if (!status.verified && status.rawTotal < minVotes) return false
    return verdict.tugPct >= cutoffPercent
}
