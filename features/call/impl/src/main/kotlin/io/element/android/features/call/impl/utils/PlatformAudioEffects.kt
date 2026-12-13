/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.call.impl.utils

import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import timber.log.Timber

/**
 * The platform (audio HAL) effects that matter for a voice call.
 */
enum class PlatformAudioEffect {
    AcousticEchoCanceler,
    NoiseSuppressor,
    AutomaticGainControl,
}

/**
 * An effect that has been created on an audio session and can be toggled.
 *
 * Only created by a [PlatformAudioEffectBackend]; holds a native resource, so callers must [release] it.
 */
interface AttachedPlatformEffect {
    /** The implementor reported by the effect descriptor, e.g. the vendor effect library. */
    val implementor: String?

    fun setEnabled(enabled: Boolean): Boolean

    fun isEnabled(): Boolean

    fun release()
}

/**
 * Seam over the Android `audiofx` APIs, so the attach logic can be exercised without a device.
 */
interface PlatformAudioEffectBackend {
    fun isAvailable(effect: PlatformAudioEffect): Boolean

    /**
     * Creates [effect] on [audioSessionId], or returns `null` when the platform refuses that session.
     *
     * A refusal is the normal case for a session id the effect cannot be bound to, which is why
     * [PlatformEffectAttacher] retries across a window of candidate sessions.
     */
    fun create(effect: PlatformAudioEffect, audioSessionId: Int): AttachedPlatformEffect?
}

/**
 * Outcome of trying to attach one platform effect.
 */
sealed interface PlatformEffectAttachResult {
    /** The effect was created on [audioSessionId] after [attempts] attempts. */
    data class Attached(
        val effect: AttachedPlatformEffect,
        val audioSessionId: Int,
        val attempts: Int,
    ) : PlatformEffectAttachResult

    /** The effect is not supported on this device, or no usable base session id was supplied. */
    data object Unavailable : PlatformEffectAttachResult

    /** Every session in the window was refused. */
    data class Rejected(
        val baseSessionId: Int,
        val window: Int,
    ) : PlatformEffectAttachResult
}

/**
 * Attaches platform audio effects the way WhatsApp does.
 *
 * `AcousticEchoCanceler.create(sessionId)` returns `null` (or throws) when the id does not match the live capture
 * session, and the session id an app believes it holds is often offset from the one the audio HAL actually uses.
 * WhatsApp's `hackBuiltInAec` therefore scans a window of candidate sessions instead of trusting a single id, trying
 * `base + 3` first. This is that strategy, expressed over [PlatformAudioEffectBackend] so it can be tested.
 *
 * One deliberate deviation: WhatsApp's loop maps `i2 == 0` to `base + 3` and then continues from `base + 1`, so it never
 * tries `base` itself. [scanOrder] keeps the `base + 3` preference but also covers `base`, because on devices where the
 * offset is zero that missing candidate is the only one that would have bound.
 */
object PlatformEffectAttacher {
    /** Number of extra sessions tried after the base id. WhatsApp uses the same 50-session window. */
    const val DEFAULT_SCAN_WINDOW = 50

    /**
     * Offset applied to the very first attempt. WhatsApp tries `base + 3` before `base`, which points at a
     * systematic offset between the session id it tracks and the one the HAL binds effects to.
     */
    private const val FIRST_SESSION_OFFSET = 3

    /**
     * The candidate session ids to try, in order: `base + 3` first, then `base`, `base + 1`, … `base + window`.
     *
     * The list is deduplicated and always has `window + 1` entries.
     */
    internal fun scanOrder(baseSessionId: Int, window: Int = DEFAULT_SCAN_WINDOW): List<Int> {
        val preferred = baseSessionId + FIRST_SESSION_OFFSET
        return buildList(window + 1) {
            if (preferred in baseSessionId..baseSessionId + window) add(preferred)
            for (offset in 0..window) {
                val candidate = baseSessionId + offset
                if (candidate != preferred) add(candidate)
            }
        }
    }

    fun attach(
        backend: PlatformAudioEffectBackend,
        effect: PlatformAudioEffect,
        baseSessionId: Int,
        enabled: Boolean = true,
        window: Int = DEFAULT_SCAN_WINDOW,
    ): PlatformEffectAttachResult {
        if (baseSessionId < 0 || !backend.isAvailable(effect)) {
            return PlatformEffectAttachResult.Unavailable
        }

        for ((attempt, audioSessionId) in scanOrder(baseSessionId, window).withIndex()) {
            val created = runCatching { backend.create(effect, audioSessionId) }.getOrNull()
            if (created != null) {
                runCatching { created.setEnabled(enabled) }
                Timber.i(
                    "Audio: attached ${effect.name} on session $audioSessionId " +
                        "(base $baseSessionId, attempt ${attempt + 1}, implementor ${created.implementor})"
                )
                return PlatformEffectAttachResult.Attached(
                    effect = created,
                    audioSessionId = audioSessionId,
                    attempts = attempt + 1,
                )
            }
        }

        Timber.i("Audio: could not attach ${effect.name}, base session $baseSessionId, window $window")
        return PlatformEffectAttachResult.Rejected(baseSessionId = baseSessionId, window = window)
    }
}

/**
 * What the device reports about platform audio effects, for logging a call's effective audio state.
 *
 * WhatsApp records the same information per call (`builtin_aec_available`, `builtin_aec_implementor`), which is what
 * makes an "echo is bad" report diagnosable instead of anecdotal.
 */
data class PlatformAudioEffectDiagnostics(
    val availability: Map<PlatformAudioEffect, Boolean>,
) {
    fun format(): String = PlatformAudioEffect.entries.joinToString(separator = ", ") { effect ->
        "${effect.name}=${if (availability[effect] == true) "available" else "unavailable"}"
    }
}

/**
 * Reports which platform effects the device supports.
 *
 * In the WebView call path the app does not own the capture session: Element Call's `getUserMedia` runs inside the
 * WebView and the audio session id is not exposed to the host. The platform effects are therefore applied by the
 * capture path itself, and only become reachable when the audio mode is [android.media.AudioManager.MODE_IN_COMMUNICATION].
 * What the host can do is verify that the effects exist and log the result.
 */
fun PlatformAudioEffectBackend.diagnostics(): PlatformAudioEffectDiagnostics = PlatformAudioEffectDiagnostics(
    availability = PlatformAudioEffect.entries.associateWith { effect ->
        runCatching { isAvailable(effect) }.getOrDefault(false)
    }
)

/**
 * [PlatformAudioEffectBackend] backed by the Android `audiofx` classes.
 */
class AndroidPlatformAudioEffectBackend : PlatformAudioEffectBackend {
    override fun isAvailable(effect: PlatformAudioEffect): Boolean = when (effect) {
        PlatformAudioEffect.AcousticEchoCanceler -> AcousticEchoCanceler.isAvailable()
        PlatformAudioEffect.NoiseSuppressor -> NoiseSuppressor.isAvailable()
        PlatformAudioEffect.AutomaticGainControl -> AutomaticGainControl.isAvailable()
    }

    override fun create(effect: PlatformAudioEffect, audioSessionId: Int): AttachedPlatformEffect? {
        val audioEffect: AudioEffect = when (effect) {
            PlatformAudioEffect.AcousticEchoCanceler -> AcousticEchoCanceler.create(audioSessionId)
            PlatformAudioEffect.NoiseSuppressor -> NoiseSuppressor.create(audioSessionId)
            PlatformAudioEffect.AutomaticGainControl -> AutomaticGainControl.create(audioSessionId)
        } ?: return null
        return AndroidAttachedPlatformEffect(audioEffect)
    }
}

private class AndroidAttachedPlatformEffect(
    private val audioEffect: AudioEffect,
) : AttachedPlatformEffect {
    override val implementor: String?
        get() = runCatching { audioEffect.descriptor?.implementor }.getOrNull()

    // `setEnabled` returns a status code rather than Unit, so Kotlin does not synthesise a
    // property setter here; call it explicitly and treat SUCCESS as the only success.
    override fun setEnabled(enabled: Boolean): Boolean =
        runCatching { audioEffect.setEnabled(enabled) == AudioEffect.SUCCESS }.getOrDefault(false)

    override fun isEnabled(): Boolean = runCatching { audioEffect.enabled }.getOrDefault(false)

    override fun release() {
        runCatching { audioEffect.release() }
    }
}
