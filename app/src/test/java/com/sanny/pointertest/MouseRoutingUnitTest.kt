package com.sanny.pointertest

import android.view.MotionEvent
import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
class MouseRoutingUnitTest {

    @Test
    fun testPointerEngineHardwareMouseSuppressesNotTouchableFlag() {
        val engine = PointerEngine()
        engine.initializePosition(1080, 2400)
        engine.setMode(PointerMode.MOUSE)
        engine.setHardwareMouseActive(true)

        var notTouchableCalled = false
        var relativeDx = 0f
        var relativeDy = 0f
        engine.onMouseNotTouchableRequired = { _ -> notTouchableCalled = true }
        engine.onMouseRelativeMoved = { dx, dy ->
            relativeDx += dx
            relativeDy += dy
        }

        engine.setClickModeForGesture(ClickMode.SEIMBANG)
        engine.setHoverRealtimeForGesture(true)

        val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 500f, 500f, 0)
        val move1 = MotionEvent.obtain(0L, 16L, MotionEvent.ACTION_MOVE, 500.4f, 500.3f, 0)
        val move2 = MotionEvent.obtain(0L, 32L, MotionEvent.ACTION_MOVE, 501.2f, 500.9f, 0)
        val up = MotionEvent.obtain(0L, 48L, MotionEvent.ACTION_UP, 501.2f, 500.9f, 0)

        engine.onTouchEvent(down)
        engine.onTouchEvent(move1)
        engine.onTouchEvent(move2)
        engine.onTouchEvent(up)

        down.recycle()
        move1.recycle()
        move2.recycle()
        up.recycle()

        assertFalse("Hardware UHID mouse should never trigger FLAG_NOT_TOUCHABLE", notTouchableCalled)
        assertTrue("Relative mouse delta X must be emitted", relativeDx > 0.5f)
        assertTrue("Relative mouse delta Y must be emitted", relativeDy > 0.5f)
    }

    @Test
    fun testRawTouchPreservesSubPixelRemainderAcrossTouches() {
        val deviceInfo = TouchInputDeviceInfo(
            path = "/dev/input/event0",
            name = "TestTouch",
            absMinX = 0,
            absMaxX = 10000,
            absMinY = 0,
            absMaxY = 10000,
            isMultiTouchTypeB = true,
            isDirect = true,
            summary = "TestTouch"
        )

        var totalDx = 0
        var totalDy = 0
        val processor = RawTouchGestureProcessor(
            deviceInfo = deviceInfo,
            is64Bit = true,
            onRelativeMove = { dx, dy ->
                totalDx += dx
                totalDy += dy
            },
            onMouseDragStart = {},
            onMouseDragEnd = { _, _, _, _ -> },
            onMouseClick = {},
            onMouseWheel = {}
        )
        processor.updateConfig(
            screenWidth = 1000,
            screenHeight = 1000,
            rotation = Surface.ROTATION_0,
            sensitivity = 1.0f,
            clickMode = ClickMode.SEIMBANG,
            routingActive = true,
            excludedRects = emptyList()
        )

        // 1 unit raw = 0.1px screen. Geser 4 raw unit = 0.4px (di bawah 0.5px -> sisa 0.4px).
        // Lalu lepas jari, sentuh lagi, geser 4 raw unit = 0.4px -> total sisa 0.8px -> roundToInt() = 1px!
        val packet = ByteBuffer.allocate(24 * 24).order(ByteOrder.LITTLE_ENDIAN)
        fun appendEvent(type: Int, code: Int, value: Int) {
            packet.putLong(0L) // tv_sec
            packet.putLong(0L) // tv_usec
            packet.putShort(type.toShort())
            packet.putShort(code.toShort())
            packet.putInt(value)
        }

        // Sentuhan 1: down di (1000, 1000), geser ke (1004, 1004), lalu up
        appendEvent(0x03, 0x39, 1) // ABS_MT_TRACKING_ID = 1
        appendEvent(0x03, 0x35, 1000)
        appendEvent(0x03, 0x36, 1000)
        appendEvent(0x00, 0x00, 0) // SYN_REPORT

        appendEvent(0x03, 0x35, 1004) // +0.4px
        appendEvent(0x03, 0x36, 1004) // +0.4px
        appendEvent(0x00, 0x00, 0)

        appendEvent(0x03, 0x39, -1) // UP
        appendEvent(0x00, 0x00, 0)

        // Sentuhan 2: down di (2000, 2000), geser ke (2004, 2004), lalu up
        appendEvent(0x03, 0x39, 2)
        appendEvent(0x03, 0x35, 2000)
        appendEvent(0x03, 0x36, 2000)
        appendEvent(0x00, 0x00, 0)

        appendEvent(0x03, 0x35, 2004) // +0.4px => akumulasi 0.8px => 1px
        appendEvent(0x03, 0x36, 2004)
        appendEvent(0x00, 0x00, 0)

        appendEvent(0x03, 0x39, -1)
        appendEvent(0x00, 0x00, 0)

        val bytes = packet.array()
        processor.feedBytes(bytes, packet.position())
        processor.shutdown()

        assertEquals("Sub-pixel X remainder should accumulate across touches", 1, totalDx)
        assertEquals("Sub-pixel Y remainder should accumulate across touches", 1, totalDy)
    }
}
