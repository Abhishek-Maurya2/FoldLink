package com.foldlink.app.input

import android.view.MotionEvent
import com.foldlink.app.device.DisplayMode
import com.foldlink.app.scrcpy.ScrcpyProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopInputMapperTest {

    private data class TouchCall(val action: Int, val x: Int, val y: Int, val buttons: Int, val pointerId: Long = 0L)
    private data class ScrollCall(val x: Int, val y: Int, val h: Float, val v: Float)

    private class FakeInputSink(
        override val displayMode: DisplayMode = DisplayMode.FREEFORM_APP,
        override val videoWidth: Int = 832,
        override val videoHeight: Int = 1312
    ) : RemoteInputSink {
        val touches = mutableListOf<TouchCall>()
        val scrolls = mutableListOf<ScrollCall>()

        override fun sendTouch(action: Int, pointerId: Long, x: Int, y: Int, pressure: Float, actionButton: Int, buttons: Int) {
            touches.add(TouchCall(action, x, y, buttons, pointerId))
        }

        override fun sendScroll(x: Int, y: Int, hScroll: Float, vScroll: Float, buttons: Int) {
            scrolls.add(ScrollCall(x, y, hScroll, vScroll))
        }

        override fun sendKey(action: Int, keyCode: Int, repeat: Int, metaState: Int) {}
        override fun sendKeyPress(keyCode: Int, metaState: Int) {}
        override fun sendText(text: String) {}
        override fun sendBackOrWake() {}
        override fun rotateDevice() {}
        override fun expandNotifications() {}
    }

    private fun createMapper(
        sink: FakeInputSink,
        nowProvider: () -> Long,
        scheduledTasks: MutableList<Pair<Long, Runnable>> = mutableListOf()
    ): DesktopInputMapper {
        return DesktopInputMapper(
            sessionProvider = { sink },
            onPasteRequested = {},
            onCopyRequested = {},
            onTogglePhoneScreenShortcut = {},
            clockMs = nowProvider,
            postDelayed = { delayMs, runnable ->
                val item = (nowProvider() + delayMs) to runnable
                scheduledTasks.add(item)
                val cancel: () -> Unit = { scheduledTasks.remove(item) }
                cancel
            }
        )
    }

    @Test
    fun mapsSurfaceCoordinatesAccuratelyAcrossCornersAndCenter() {
        assertEquals(0 to 0, DesktopInputMapper.mapPointToVideo(0f, 0f, 400, 800, 1088, 1712))
        assertEquals(544 to 856, DesktopInputMapper.mapPointToVideo(200f, 400f, 400, 800, 1088, 1712))
        assertEquals(1087 to 1711, DesktopInputMapper.mapPointToVideo(420f, 820f, 400, 800, 1088, 1712))
        assertEquals(0 to 0, DesktopInputMapper.mapPointToVideo(-15f, -5f, 400, 800, 1088, 1712))
    }

    @Test
    fun computesExactAspectFitWithoutClippingForPortraitInWideWindow() {
        val (fitW, fitH) = DesktopInputMapper.computeAspectFitSize(900, 700, 1088, 1712)
        assertEquals(700, fitH)
        assertTrue("Expected fitW <= 900 and preserving ratio, got $fitW", fitW in 440..448)
    }

    @Test
    fun computesExactAspectFitWithoutClippingForLandscapeMirrorInTallWindow() {
        val (fitW, fitH) = DesktopInputMapper.computeAspectFitSize(600, 900, 1920, 1080)
        assertEquals(600, fitW)
        assertTrue("Expected fitH preserving 16:9 ratio, got $fitH", fitH in 335..340)
    }

    @Test
    fun computesExactAspectFitForFold4x3InWidescreenWindow() {
        val (fitW, fitH) = DesktopInputMapper.computeAspectFitSize(1280, 720, 1856, 1408)
        assertEquals(720, fitH)
        assertTrue("Expected fitW preserving Fold 4:3 ratio, got $fitW", fitW in 945..955)
    }

    @Test
    fun scalesFractionalTouchpadScrollCleanly() {
        assertEquals(0f, DesktopInputMapper.scaleScrollDelta(0f), 0.0001f)
        assertTrue(DesktopInputMapper.scaleScrollDelta(-0.1f) < -0.4f)
        assertTrue(DesktopInputMapper.scaleScrollDelta(0.5f) > 1.0f)
        assertEquals(14f, DesktopInputMapper.scaleScrollDelta(50f), 0.0001f)
        assertEquals(-14f, DesktopInputMapper.scaleScrollDelta(-50f), 0.0001f)
    }

    @Test
    fun android14TwoFingerSwipeProducesPureScrollAndZeroClicks() {
        val sink = FakeInputSink()
        var now = 1000L
        val mapper = createMapper(sink, { now })

        // Android 14–17 TouchpadInputMapper sends ACTION_DOWN -> MOVE -> UP with CLASSIFICATION_TWO_FINGER_SWIPE
        mapper.handleTouchpadAction(
            sink, MotionEvent.ACTION_DOWN, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE,
            0, 300f, 500f, 600, 1000, 832, 1312
        )
        now += 16
        mapper.handleTouchpadAction(
            sink, MotionEvent.ACTION_MOVE, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE,
            0, 300f, 440f, 600, 1000, 832, 1312
        )
        now += 16
        mapper.handleTouchpadAction(
            sink, MotionEvent.ACTION_MOVE, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE,
            0, 300f, 380f, 600, 1000, 832, 1312
        )
        now += 16
        mapper.handleTouchpadAction(
            sink, MotionEvent.ACTION_UP, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE,
            0, 300f, 380f, 600, 1000, 832, 1312
        )

        assertTrue("2-finger swipe MUST NEVER emit any touch/click events!", sink.touches.isEmpty())
        assertEquals(2, sink.scrolls.size)
        assertTrue("Swiping fingers up (dy < 0) scrolls page down (vScroll < 0)", sink.scrolls[0].v < 0f)
    }

    @Test
    fun unclassifiedButtonZeroSwipePromotesToScrollWithZeroClicks() {
        val sink = FakeInputSink()
        var now = 2000L
        val mapper = createMapper(sink, { now })

        // Even if OS omits CLASSIFICATION_TWO_FINGER_SWIPE, buttonState==0 + movement > 6px -> pure scroll!
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_DOWN, 0, 0, 250f, 500f, 600, 1000, 832, 1312)
        now += 16
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_MOVE, 0, 0, 250f, 450f, 600, 1000, 832, 1312)
        now += 16
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_UP, 0, 0, 250f, 450f, 600, 1000, 832, 1312)

        assertTrue("Unclassified buttonState==0 swipe MUST NEVER emit touch clicks!", sink.touches.isEmpty())
        assertEquals(1, sink.scrolls.size)
        assertTrue(sink.scrolls[0].v < 0f)
    }

    @Test
    fun staggeredFingerMicroTapRightAfterScrollIsSuppressedWhileDeliberateClickWorks() {
        val sink = FakeInputSink()
        var now = 3000L
        val timers = mutableListOf<Pair<Long, Runnable>>()
        val mapper = createMapper(sink, { now }, timers)

        // 1. User finishes a 2-finger scroll
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_DOWN, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 300f, 500f, 600, 1000, 832, 1312)
        now += 16
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_MOVE, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 300f, 430f, 600, 1000, 832, 1312)
        now += 16
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_UP, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 300f, 430f, 600, 1000, 832, 1312)

        // 2. 40ms later, staggered finger lift causes a 15ms phantom micro-tap (even with BUTTON_PRIMARY!)
        now += 40
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_DOWN, 0, MotionEvent.BUTTON_PRIMARY, 300f, 430f, 600, 1000, 832, 1312)
        now += 15
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_UP, 0, 0, 300f, 430f, 600, 1000, 832, 1312)
        assertTrue("Phantom micro-tap right after scroll MUST be suppressed!", sink.touches.isEmpty())

        // 3. 300ms later (user stopped scrolling and clicks an Amazon product) -> instant 0ms click!
        now += 300
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_DOWN, 0, MotionEvent.BUTTON_PRIMARY, 300f, 430f, 600, 1000, 832, 1312)
        assertEquals(1, sink.touches.size)
        assertEquals(MotionEvent.ACTION_DOWN, sink.touches[0].action)
        now += 50
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_UP, 0, 0, 300f, 430f, 600, 1000, 832, 1312)
        assertEquals(2, sink.touches.size)
        assertEquals(MotionEvent.ACTION_UP, sink.touches[1].action)
    }

    @Test
    fun actionCancelSendsCancelBeforePointerCleanupNeverDirectClick() {
        val sink = FakeInputSink()
        var now = 5000L
        val mapper = createMapper(sink, { now })

        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_DOWN, 0, MotionEvent.BUTTON_PRIMARY, 300f, 500f, 600, 1000, 832, 1312)
        now += 20
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_CANCEL, 0, 0, 300f, 500f, 600, 1000, 832, 1312)

        assertEquals(3, sink.touches.size)
        assertEquals(MotionEvent.ACTION_DOWN, sink.touches[0].action)
        assertEquals(MotionEvent.ACTION_CANCEL, sink.touches[1].action)
        assertEquals(MotionEvent.ACTION_UP, sink.touches[2].action)
    }

    @Test
    fun horizontalTwoFingerSwipeInPhoneAppDrivesCarouselPastTouchSlopWithoutClicking() {
        val sink = FakeInputSink(displayMode = DisplayMode.FREEFORM_APP, videoWidth = 832, videoHeight = 1312)
        var now = 6000L
        val mapper = createMapper(sink, { now })

        // User swipes 2 fingers RIGHT-to-LEFT on an Amazon horizontal carousel (dx < 0 reveals items on the right)
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_DOWN, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 400f, 500f, 600, 1000, 832, 1312)
        now += 16
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_MOVE, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 380f, 500f, 600, 1000, 832, 1312)
        now += 16
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_MOVE, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 320f, 502f, 600, 1000, 832, 1312)
        now += 16
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_UP, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 320f, 502f, 600, 1000, 832, 1312)

        assertTrue("Phone app horizontal carousel uses slop-armed finger drag, not ignored AXIS_HSCROLL", sink.scrolls.isEmpty())
        assertTrue("Expected DOWN + >=2 MOVEs + UP", sink.touches.size >= 4)
        assertEquals(MotionEvent.ACTION_DOWN, sink.touches.first().action)
        assertEquals(MotionEvent.ACTION_UP, sink.touches.last().action)
        val anchorX = sink.touches.first().x
        val anchorY = sink.touches.first().y
        val endX = sink.touches.last().x
        assertTrue("Horizontal drag must move LEFT (endX < anchorX) and exceed touchSlop (>=36px)", (anchorX - endX) >= 36)
        assertTrue("Y stays strictly locked on horizontal swipe", sink.touches.all { it.y == anchorY })
    }

    @Test
    fun shortHorizontalTwoFingerJitterNeverSendsTouchDown() {
        val sink = FakeInputSink(displayMode = DisplayMode.FREEFORM_APP, videoWidth = 832, videoHeight = 1312)
        var now = 7000L
        val mapper = createMapper(sink, { now })

        // Tiny 10px horizontal twitch (<14px arm threshold & <36px video slop) -> ZERO touches sent!
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_DOWN, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 300f, 500f, 600, 1000, 832, 1312)
        now += 16
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_MOVE, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 290f, 500f, 600, 1000, 832, 1312)
        now += 16
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_UP, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 290f, 500f, 600, 1000, 832, 1312)

        assertTrue("Short horizontal twitch MUST NOT emit any touch events!", sink.touches.isEmpty())
    }

    @Test
    fun horizontalTwoFingerSwipeInNativeMirrorModeAlsoDrivesCarouselDragWithoutClick() {
        val sink = FakeInputSink(displayMode = DisplayMode.NATIVE_MIRROR, videoWidth = 1080, videoHeight = 2340)
        var now = 8000L
        val mapper = createMapper(sink, { now })

        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_DOWN, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 400f, 500f, 500, 1000, 1080, 2340)
        now += 16
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_MOVE, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 360f, 500f, 500, 1000, 1080, 2340)
        now += 16
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_MOVE, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 300f, 500f, 500, 1000, 1080, 2340)
        now += 16
        mapper.handleTouchpadAction(sink, MotionEvent.ACTION_UP, DesktopInputMapper.CLASSIFICATION_TWO_FINGER_SWIPE, 0, 300f, 500f, 500, 1000, 1080, 2340)

        assertTrue("Native mirror horizontal swipe also uses slop-armed finger drag", sink.scrolls.isEmpty())
        assertTrue("Expected DOWN + >=2 MOVEs + UP", sink.touches.size >= 4)
        assertEquals(MotionEvent.ACTION_DOWN, sink.touches.first().action)
        assertEquals(MotionEvent.ACTION_UP, sink.touches.last().action)
        assertTrue((sink.touches.first().x - sink.touches.last().x) >= 36)
    }

    @Test
    fun horizontalActionScrollWheelInPhoneAppDrivesContinuousCarouselDragAndAutoReleases() {
        val sink = FakeInputSink(displayMode = DisplayMode.FREEFORM_APP, videoWidth = 832, videoHeight = 1312)
        var now = 9000L
        val timers = mutableListOf<Pair<Long, Runnable>>()
        val mapper = createMapper(sink, { now }, timers)

        // Two horizontal wheel ticks (rawH > 0 = scroll right -> finger drags left)
        mapper.handleScrollValues(sink, 1.0f, 0f, 350f, 500f, 600, 1000, 832, 1312)
        now += 20
        mapper.handleScrollValues(sink, 1.0f, 0f, 350f, 500f, 600, 1000, 832, 1312)

        assertTrue("Continuous horizontal wheel should keep finger armed before idle timeout", sink.touches.last().action == MotionEvent.ACTION_MOVE)
        assertEquals(1, timers.size)

        // Fire 95ms idle auto-release timer -> lifts finger cleanly!
        now += 100
        timers.removeAt(0).second.run()
        assertEquals(MotionEvent.ACTION_UP, sink.touches.last().action)
        assertTrue("Finger dragged left (endX < startX)", sink.touches.last().x < sink.touches.first().x)
    }

    @Test
    fun primaryMouseClickInFreeformAndNativeMirrorEmitsCleanDownAndUp() {
        listOf(DisplayMode.FREEFORM_APP, DisplayMode.NATIVE_MIRROR).forEach { mode ->
            val sink = FakeInputSink(displayMode = mode, videoWidth = 832, videoHeight = 1312)
            var now = 10_000L
            val mapper = createMapper(sink, { now })

            mapper.handleTouchpadAction(sink, MotionEvent.ACTION_DOWN, 0, MotionEvent.BUTTON_PRIMARY, 300f, 500f, 600, 1000, 832, 1312)
            now += 35
            mapper.handleTouchpadAction(sink, MotionEvent.ACTION_UP, 0, 0, 300f, 500f, 600, 1000, 832, 1312)

            assertEquals("Expected DOWN + UP for $mode", 2, sink.touches.size)
            assertEquals(MotionEvent.ACTION_DOWN, sink.touches[0].action)
            assertEquals(MotionEvent.ACTION_UP, sink.touches[1].action)
            assertEquals(ScrcpyProtocol.POINTER_ID_MOUSE, sink.touches[0].pointerId)
        }
    }

    @Test
    fun composeWithDeadAccentReturnsOriginalCharWhenZeroOrStubbed() {
        assertEquals('a'.code, DesktopInputMapper.composeWithDeadAccent(0, 'a'.code))
        // Without Android KeyCharacterMap runtime, non-zero dead accent safely falls back to charCode
        assertEquals('a'.code, DesktopInputMapper.composeWithDeadAccent('\u00B4'.code, 'a'.code))
    }

    @Test
    fun resetCancelsPendingHorizontalScrollReleaseTimer() {
        val sink = FakeInputSink(displayMode = DisplayMode.FREEFORM_APP, videoWidth = 832, videoHeight = 1312)
        val now = 11_000L
        val timers = mutableListOf<Pair<Long, Runnable>>()
        val mapper = createMapper(sink, { now }, timers)

        mapper.handleScrollValues(sink, 1.0f, 0f, 350f, 500f, 600, 1000, 832, 1312)
        assertEquals(1, timers.size)

        mapper.reset()
        assertTrue(timers.isEmpty())
    }
}
