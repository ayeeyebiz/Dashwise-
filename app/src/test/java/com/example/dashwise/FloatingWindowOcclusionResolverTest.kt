package com.example.dashwise

import com.example.dashwise.services.FloatingWindowOcclusionResolver
import com.example.dashwise.services.FloatingWindowOcclusionResolver.ScreenBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingWindowOcclusionResolverTest {

    private val screenW = 1080
    private val screenH = 2424

    @Test
    fun pipVideoWindowIsClassifiedAsFloatingAndNotFullscreenApp() {
        val slingPip = ScreenBox(left = 540, top = 1600, right = 1040, bottom = 1920)
        assertTrue(
            FloatingWindowOcclusionResolver.isFloatingVideoOrOverlay(
                isInPictureInPictureMode = true,
                isSystemWindowType = false,
                isApplicationWindowType = true,
                windowLayer = 5,
                targetWindowLayer = 3,
                bounds = slingPip,
                screenWidth = screenW,
                screenHeight = screenH
            )
        )
        assertFalse(
            FloatingWindowOcclusionResolver.isFullscreenForegroundApp(
                isInPictureInPictureMode = true,
                isApplicationWindowType = true,
                bounds = slingPip,
                screenWidth = screenW,
                screenHeight = screenH
            )
        )
    }

    @Test
    fun systemOverlayFloatingVideoIsClassifiedWhileStatusBarIsIgnored() {
        val floatingPlayer = ScreenBox(left = 560, top = 1500, right = 1050, bottom = 1850)
        val statusBar = ScreenBox(left = 0, top = 0, right = 1080, bottom = 128)
        val navBar = ScreenBox(left = 0, top = 2350, right = 1080, bottom = 2424)

        assertTrue(
            FloatingWindowOcclusionResolver.isFloatingVideoOrOverlay(
                isInPictureInPictureMode = false,
                isSystemWindowType = true,
                isApplicationWindowType = false,
                windowLayer = 10,
                targetWindowLayer = 2,
                bounds = floatingPlayer,
                screenWidth = screenW,
                screenHeight = screenH
            )
        )
        assertFalse(
            FloatingWindowOcclusionResolver.isFloatingVideoOrOverlay(
                isInPictureInPictureMode = false,
                isSystemWindowType = true,
                isApplicationWindowType = false,
                windowLayer = 10,
                targetWindowLayer = 2,
                bounds = statusBar,
                screenWidth = screenW,
                screenHeight = screenH
            )
        )
        assertFalse(
            FloatingWindowOcclusionResolver.isFloatingVideoOrOverlay(
                isInPictureInPictureMode = false,
                isSystemWindowType = true,
                isApplicationWindowType = false,
                windowLayer = 10,
                targetWindowLayer = 2,
                bounds = navBar,
                screenWidth = screenW,
                screenHeight = screenH
            )
        )
    }

    @Test
    fun fullscreenForeignAppIsDetectedSoOverlayStillHidesWhenLeavingDoorDash() {
        val homeOrMessages = ScreenBox(left = 0, top = 0, right = 1080, bottom = 2424)
        assertTrue(
            FloatingWindowOcclusionResolver.isFullscreenForegroundApp(
                isInPictureInPictureMode = false,
                isApplicationWindowType = true,
                bounds = homeOrMessages,
                screenWidth = screenW,
                screenHeight = screenH
            )
        )
        assertFalse(
            FloatingWindowOcclusionResolver.isFloatingVideoOrOverlay(
                isInPictureInPictureMode = false,
                isSystemWindowType = false,
                isApplicationWindowType = true,
                windowLayer = 8,
                targetWindowLayer = 2,
                bounds = homeOrMessages,
                screenWidth = screenW,
                screenHeight = screenH
            )
        )
    }

    @Test
    fun pickUnobstructedTapPointMovesAroundPartialPipOverlapOnWideButton() {
        val acceptButton = ScreenBox(left = 60, top = 1980, right = 1020, bottom = 2130)
        // Sling PiP parked over the right half and center of the Accept button
        val slingPip = ScreenBox(left = 480, top = 1850, right = 1060, bottom = 2200)

        val pt = FloatingWindowOcclusionResolver.pickUnobstructedTapPoint(
            target = acceptButton,
            occluders = listOf(slingPip),
            preferredX = 540f,
            preferredY = 2055f
        )

        assertNotNull("Unobstructed left half of wide Accept button should be tappable", pt)
        val (x, y) = pt!!
        assertTrue("Tap x=$x must stay inside button left edge", x >= acceptButton.left && x < slingPip.left)
        assertTrue("Tap y=$y must stay inside button height", y >= acceptButton.top && y <= acceptButton.bottom)
        assertFalse(FloatingWindowOcclusionResolver.isPointObstructed(x, y, listOf(slingPip)))
    }

    @Test
    fun pickUnobstructedTapPointReturnsNullWhenFloatingVideoFullyCoversButton() {
        val declineButton = ScreenBox(left = 780, top = 140, right = 1020, bottom = 240)
        val slingPip = ScreenBox(left = 540, top = 80, right = 1080, bottom = 420)

        val pt = FloatingWindowOcclusionResolver.pickUnobstructedTapPoint(
            target = declineButton,
            occluders = listOf(slingPip),
            preferredX = 900f,
            preferredY = 190f
        )

        assertNull("Fully buried button must not fire a blind tap into the floating video", pt)
    }

    @Test
    fun pickUnobstructedTapPointPreservesCenterWhenClear() {
        val acceptButton = ScreenBox(left = 60, top = 1980, right = 1020, bottom = 2130)
        val slingPipTopRight = ScreenBox(left = 600, top = 200, right = 1060, bottom = 520)

        val pt = FloatingWindowOcclusionResolver.pickUnobstructedTapPoint(
            target = acceptButton,
            occluders = listOf(slingPipTopRight),
            preferredX = 540f,
            preferredY = 2055f
        )

        assertEquals(540f to 2055f, pt)
    }
}
