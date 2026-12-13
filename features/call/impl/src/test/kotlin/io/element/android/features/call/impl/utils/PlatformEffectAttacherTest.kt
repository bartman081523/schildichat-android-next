/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.call.impl.utils

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Tests for [PlatformEffectAttacher], which mirrors WhatsApp's `hackBuiltInAec` session-scan strategy.
 */
class PlatformEffectAttacherTest {
    private val backend = FakePlatformAudioEffectBackend()

    @Test
    fun `an unavailable effect is reported as unavailable without scanning`() {
        backend.available[PlatformAudioEffect.AcousticEchoCanceler] = false

        val result = PlatformEffectAttacher.attach(
            backend = backend,
            effect = PlatformAudioEffect.AcousticEchoCanceler,
            baseSessionId = 100,
        )

        assertThat(result).isEqualTo(PlatformEffectAttachResult.Unavailable)
        assertThat(backend.createCalls).isEmpty()
    }

    @Test
    fun `a negative base session id is reported as unavailable`() {
        val result = PlatformEffectAttacher.attach(
            backend = backend,
            effect = PlatformAudioEffect.AcousticEchoCanceler,
            baseSessionId = -1,
        )

        assertThat(result).isEqualTo(PlatformEffectAttachResult.Unavailable)
        assertThat(backend.createCalls).isEmpty()
    }

    @Test
    fun `the first attempt uses the base session id plus three`() {
        backend.acceptingSessions += 103

        val result = PlatformEffectAttacher.attach(
            backend = backend,
            effect = PlatformAudioEffect.AcousticEchoCanceler,
            baseSessionId = 100,
        )

        assertThat(result).isInstanceOf(PlatformEffectAttachResult.Attached::class.java)
        assertThat((result as PlatformEffectAttachResult.Attached).audioSessionId).isEqualTo(103)
        assertThat(result.attempts).isEqualTo(1)
        assertThat(backend.createCalls).containsExactly(103)
    }

    @Test
    fun `a refused session falls through to the next candidate in the window`() {
        // 103 (first attempt) and 100, 101, 102 are all refused; 104 is the first that binds.
        backend.acceptingSessions += 104

        val result = PlatformEffectAttacher.attach(
            backend = backend,
            effect = PlatformAudioEffect.AcousticEchoCanceler,
            baseSessionId = 100,
        )

        assertThat(result).isInstanceOf(PlatformEffectAttachResult.Attached::class.java)
        assertThat((result as PlatformEffectAttachResult.Attached).audioSessionId).isEqualTo(104)
        // 103 is tried first, then the window in order; each candidate is tried exactly once.
        assertThat(backend.createCalls).containsExactly(103, 100, 101, 102, 104).inOrder()
    }

    @Test
    fun `the scan order prefers the offset session and still covers the base session`() {
        assertThat(PlatformEffectAttacher.scanOrder(baseSessionId = 100, window = 4))
            .containsExactly(103, 100, 101, 102, 104)
            .inOrder()
    }

    @Test
    fun `the attached effect is enabled with the requested state`() {
        backend.acceptingSessions += 103

        PlatformEffectAttacher.attach(
            backend = backend,
            effect = PlatformAudioEffect.NoiseSuppressor,
            baseSessionId = 100,
            enabled = true,
        ) as PlatformEffectAttachResult.Attached

        // The backend is the only place that can see the created effect, so assert through it.
        assertThat(backend.lastCreatedEffect?.enabledValues).containsExactly(true)
    }

    @Test
    fun `disabling is propagated to the effect`() {
        backend.acceptingSessions += 103

        PlatformEffectAttacher.attach(
            backend = backend,
            effect = PlatformAudioEffect.NoiseSuppressor,
            baseSessionId = 100,
            enabled = false,
        ) as PlatformEffectAttachResult.Attached

        assertThat(backend.lastCreatedEffect?.enabledValues).containsExactly(false)
    }

    @Test
    fun `a window where every session is refused is reported as rejected`() {
        val result = PlatformEffectAttacher.attach(
            backend = backend,
            effect = PlatformAudioEffect.AcousticEchoCanceler,
            baseSessionId = 100,
            window = 2,
        )

        assertThat(result).isEqualTo(PlatformEffectAttachResult.Rejected(baseSessionId = 100, window = 2))
    }

    @Test
    fun `the default scan window matches the window WhatsApp uses`() {
        assertThat(PlatformEffectAttacher.DEFAULT_SCAN_WINDOW).isEqualTo(50)
    }

    @Test
    fun `an exception from the platform is treated as a refusal, not a crash`() {
        backend.throwingSessions += 103
        backend.acceptingSessions += 104

        val result = PlatformEffectAttacher.attach(
            backend = backend,
            effect = PlatformAudioEffect.AcousticEchoCanceler,
            baseSessionId = 100,
        )

        assertThat(result).isInstanceOf(PlatformEffectAttachResult.Attached::class.java)
        assertThat((result as PlatformEffectAttachResult.Attached).audioSessionId).isEqualTo(104)
    }

    @Test
    fun `diagnostics report availability per effect`() {
        backend.available[PlatformAudioEffect.AcousticEchoCanceler] = true
        backend.available[PlatformAudioEffect.NoiseSuppressor] = false
        backend.available[PlatformAudioEffect.AutomaticGainControl] = true

        val diagnostics = backend.diagnostics()

        assertThat(diagnostics.availability).containsExactly(
            PlatformAudioEffect.AcousticEchoCanceler,
            true,
            PlatformAudioEffect.NoiseSuppressor,
            false,
            PlatformAudioEffect.AutomaticGainControl,
            true,
        )
        assertThat(diagnostics.format()).isEqualTo(
            "AcousticEchoCanceler=available, NoiseSuppressor=unavailable, AutomaticGainControl=available"
        )
    }

    @Test
    fun `diagnostics survive an unavailable audiofx stack`() {
        backend.availabilityThrows = true

        val diagnostics = backend.diagnostics()

        assertThat(diagnostics.availability.values).containsExactly(false, false, false)
    }
}

private class FakePlatformAudioEffectBackend : PlatformAudioEffectBackend {
    val available = mutableMapOf<PlatformAudioEffect, Boolean>()
    val acceptingSessions = mutableSetOf<Int>()
    val throwingSessions = mutableSetOf<Int>()
    val createCalls = mutableListOf<Int>()
    var availabilityThrows = false

    /** The most recently created effect, so a test can assert what was done to it. */
    var lastCreatedEffect: FakeAttachedPlatformEffect? = null
        private set

    override fun isAvailable(effect: PlatformAudioEffect): Boolean {
        if (availabilityThrows) error("audiofx unavailable")
        return available[effect] ?: true
    }

    override fun create(effect: PlatformAudioEffect, audioSessionId: Int): AttachedPlatformEffect? {
        createCalls += audioSessionId
        if (audioSessionId in throwingSessions) error("platform refused session $audioSessionId")
        return if (audioSessionId in acceptingSessions) {
            FakeAttachedPlatformEffect().also { lastCreatedEffect = it }
        } else {
            null
        }
    }
}

private class FakeAttachedPlatformEffect : AttachedPlatformEffect {
    val enabledValues = mutableListOf<Boolean>()
    private var enabled = false

    override val implementor: String? = "fake"

    override fun setEnabled(enabled: Boolean): Boolean {
        enabledValues += enabled
        this.enabled = enabled
        return true
    }

    override fun isEnabled(): Boolean = enabled

    override fun release() = Unit
}
