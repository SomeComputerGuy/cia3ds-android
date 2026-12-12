// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import org.junit.Assert.assertEquals
import org.junit.Test

class SpaceCheckTest {

    @Test
    fun plainPipeInputIsChargedItsStagedCopy() {
        // Direct fd: measured 2.0x cache + 1.0x destination.
        assertEquals(3.0, spaceHeadroomMultiplier(isNds = false), 0.0)
        // Pipe-backed fd: the native side stages (and retains)
        // one whole input copy in cache on top of that peak.
        assertEquals(
            4.0,
            spaceHeadroomMultiplier(isNds = false, needsStaging = true),
            0.0,
        )
        assertEquals(
            3000L to 1000L,
            spaceChargeBytes(1000L, isNds = false, needsStaging = true),
        )
    }

    @Test
    fun ncsdBaseIsDirectFdPeakWithStagingChargedExplicitly() {
        assertEquals(
            3.0,
            spaceHeadroomMultiplier(
                isNds = false, threeDsRomName = true, useNcsdRebuild = true,
            ),
            0.0,
        )
        assertEquals(
            4.0,
            spaceHeadroomMultiplier(
                isNds = false, needsStaging = true,
                threeDsRomName = true, useNcsdRebuild = true,
            ),
            0.0,
        )
    }

    @Test
    fun ndsAndTwlBasesAlreadyCountTheirStagedCopy() {
        // The pipe stage is the same copy those bases count, not
        // an extra one.
        assertEquals(
            2.5,
            spaceHeadroomMultiplier(isNds = true, needsStaging = true),
            0.0,
        )
        assertEquals(
            3.0,
            spaceHeadroomMultiplier(
                isNds = true, isTwlCia = true, needsStaging = true,
            ),
            0.0,
        )
    }

    @Test
    fun zipTempAddsInEveryBranchAtPreExtractPeak() {
        assertEquals(
            4.0,
            spaceHeadroomMultiplier(isNds = false, zipTemp = true),
            0.0,
        )
        assertEquals(
            3.5,
            spaceHeadroomMultiplier(isNds = true, zipTemp = true),
            0.0,
        )
    }

    @Test
    fun unknownInputSizeChargesNothing() {
        assertEquals(
            0L to 0L,
            spaceChargeBytes(-1L, isNds = false, needsStaging = true),
        )
    }
}
