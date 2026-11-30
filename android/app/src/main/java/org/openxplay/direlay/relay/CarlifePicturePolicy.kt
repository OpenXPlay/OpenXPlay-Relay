// SPDX-FileCopyrightText: 2026 OpenXPlay.org
// SPDX-License-Identifier: AGPL-3.0-only
// Created by riko chen on 2026-11-30
package org.openxplay.direlay.relay

import org.openxplay.direlay.settings.DisplayMode
import org.openxplay.direlay.settings.RelaySettings

internal fun carlifePictureSettings(settings: RelaySettings, carlifePrimary: Boolean, headUnitReported: Boolean): RelaySettings {
    val carlifeStartup = !headUnitReported && settings.carlifeOutput && !settings.browserOutput && !settings.carlinkOutput
    return if (settings.displayMode == DisplayMode.FIXED && (carlifePrimary || carlifeStartup))
        settings.copy(displayMode = DisplayMode.AUTOMATIC) else settings
}
