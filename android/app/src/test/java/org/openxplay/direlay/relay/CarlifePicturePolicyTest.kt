// SPDX-FileCopyrightText: 2026 OpenXPlay.org
// SPDX-License-Identifier: AGPL-3.0-only
// Created by riko chen on 2026-11-30
package org.openxplay.direlay.relay

import com.shilapi.xcertplay.orchestration.MfiTarget
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.openxplay.direlay.settings.*

class CarlifePicturePolicyTest {
    private val fixed = RelaySettings(ConnectionMode.USB, MfiTarget.LOCAL, "", "", "", CarDisplayFit.default,
        autoStartOnBoot = false, autoStartWhenReady = false, localPreview = false, webPort = null,
        outputs = setOf(RelayOutput.CARLIFE), displayMode = DisplayMode.FIXED)

    @Test fun carlifePrimaryUsesAutomaticEvenWithOtherOutputsEnabled() {
        val stored = fixed.copy(outputs = fixed.outputs + setOf(RelayOutput.BROWSER, RelayOutput.CARLINK))
        assertEquals(stored.copy(displayMode = DisplayMode.AUTOMATIC),
            carlifePictureSettings(stored, carlifePrimary = true, headUnitReported = true))
        assertSame(stored, carlifePictureSettings(stored, carlifePrimary = false, headUnitReported = true))
    }

    @Test fun beforeAnyReportOnlyCarlifeWithoutBrowserOrCarlinkUsesAutomatic() {
        for (outputs in listOf(fixed.outputs, fixed.outputs + RelayOutput.DLNA)) {
            val stored = fixed.copy(outputs = outputs)
            assertEquals(stored.copy(displayMode = DisplayMode.AUTOMATIC),
                carlifePictureSettings(stored, carlifePrimary = false, headUnitReported = false))
            assertSame(stored, carlifePictureSettings(stored, carlifePrimary = false, headUnitReported = true))
        }
        for (outputs in listOf(setOf(RelayOutput.DLNA), fixed.outputs + RelayOutput.BROWSER, fixed.outputs + RelayOutput.CARLINK)) {
            val stored = fixed.copy(outputs = outputs)
            assertSame(stored, carlifePictureSettings(stored, carlifePrimary = false, headUnitReported = false))
        }
    }

    @Test fun automaticAndRelayScreenKeepTheirStoredModes() {
        for (mode in listOf(DisplayMode.AUTOMATIC, DisplayMode.RELAY_SCREEN)) {
            val stored = fixed.copy(displayMode = mode)
            assertSame(stored, carlifePictureSettings(stored, carlifePrimary = true, headUnitReported = true))
            assertSame(stored, carlifePictureSettings(stored, carlifePrimary = false, headUnitReported = false))
        }
    }
}
