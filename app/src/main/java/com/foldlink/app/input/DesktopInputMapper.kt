package com.foldlink.app.input

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import com.foldlink.app.device.DisplayMode
import com.foldlink.app.scrcpy.ScrcpyProtocol
import com.foldlink.app.scrcpy.ScrcpySession
import com.foldlink.app.util.DiagnosticLogBuffer
import kotlin.math.abs

/**
 * Translates Googlebook OS laptop touchpad, external mouse, touchscreen, scroll wheel, and
 * physical Spanish keyboard events into rock-solid scrcpy v5.0.1 control packets.
 *
 * v4.1.0 5-Layer Touchpad Anti-Phantom-Click Engine:
 * 1. Native Android 14–17 CLASSIFICATION_TWO_FINGER_SWIPE interceptor: converts touchpad two-finger
 *    swipes (and fling inertia) directly into pure scrcpy TYPE_INJECT_SCROLL_EVENT packets — NEVER
 *    injecting ACTION_DOWN/ACTION_UP touch taps onto Amazon or any other app!
 * 2. Swallows CLASSIFICATION_MULTI_FINGER_SWIPE & CLASSIFICATION_PINCH gestures cleanly.
 * 3. Unclassified buttonState==0 touchpad discriminator: never emits premature ACTION_DOWN when
 *    no physical mouse button is pressed; promotes >6px movement seamlessly into pure scroll.
 * 4. Post-scroll staggered-finger disambiguation guard (220ms window / 45ms micro-deferral) so
 *    ratcheting or lifting 2 fingers staggered never fires accidental tap-to-click events, while
 *    keeping 0ms latency for normal clicks outside scroll bursts.
 * 5. True ACTION_CANCEL abort (never turns OS-canceled touches into completed ACTION_UP clicks!).
 */
interface RemoteInputSink {
    val displayMode: DisplayMode
    val videoWidth: Int
    val videoHeight: Int
    fun sendTouch(
        action: Int,
        pointerId: Long,
        x: Int,
        y: Int,
        pressure: Float,
        actionButton: Int = 0,
        buttons: Int = 0
    )
    fun sendScroll(x: Int, y: Int, hScroll: Float, vScroll: Float, buttons: Int = 0)
    fun sendKey(action: Int, keyCode: Int, repeat: Int = 0, metaState: Int = 0)
    fun sendKeyPress(keyCode: Int, metaState: Int = 0)
    fun sendText(text: String)
    fun sendBackOrWake()
    fun rotateDevice()
    fun expandNotifications()
}

class DesktopInputMapper(
    private val sessionProvider: () -> RemoteInputSink?,
    private val onPasteRequested: () -> Unit,
    private val onCopyRequested: (isCut: Boolean) -> Unit,
    private val onTogglePhoneScreenShortcut: () -> Unit,
    private val emulateTouchProvider: () -> Boolean = { false },
    private val clockMs: () -> Long = { SystemClock.uptimeMillis() },
    private val postDelayed: (delayMs: Long, action: Runnable) -> (() -> Unit) = defaultMainThreadScheduler()
) {
    private data class DeferredPrimaryDown(
        val downTimeMs: Long,
        val localX: Float,
        val localY: Float,
        val viewWidth: Int,
        val viewHeight: Int,
        val vidW: Int,
        val vidH: Int,
        val useTouchEmulation: Boolean,
        val cancelTimer: () -> Unit
    )

    private enum class SwipeAxisLock {
        UNDECIDED,
        VERTICAL_SCROLL,
        HORIZONTAL_TOUCH_SWIPE
    }

    private var suppressNextPrimaryUp = false
    private var primaryPointerDown = false
    private var lastPrimaryUseTouchEmulation = false
    private var pendingDeadAccent = 0
    private val consumedShortcutKeyCodes = HashSet<Int>()
    private var lastHandledExtraButtonMask = 0
    private var lastHandledExtraButtonMs = 0L

    // Two-finger touchpad swipe state (Android 14–17 CLASSIFICATION_TWO_FINGER_SWIPE + unclassified fallback)
    private var twoFingerSwipeActive = false
    private var swipeAxisLock = SwipeAxisLock.UNDECIDED
    private var swipeAnchorX = 0f
    private var swipeAnchorY = 0f
    private var lastSwipeX = 0f
    private var lastSwipeY = 0f
    private var accumSwipeDxPx = 0f
    private var accumSwipeDyPx = 0f

    // Slop-armed horizontal finger swipe state (for Amazon/ViewPager2/RecyclerView horizontal carousels)
    private var horizontalTouchArmed = false
    private var horizontalTouchAnchorVx = 0
    private var horizontalTouchAnchorVy = 0
    private var horizontalTouchCurrentVx = 0f
    private var horizontalWheelAccumVideoPx = 0f
    private var horizontalWheelReleaseCancel: (() -> Unit)? = null

    // Discriminator for buttonState==0 touches on mouse/touchpad sources
    private var unpressedTouchPending = false
    private var unpressedDownX = 0f
    private var unpressedDownY = 0f
    private var unpressedDownTimeMs = 0L

    // Post-scroll click guard (prevents staggered 2-finger landing/lifting from firing phantom clicks)
    private var lastScrollTimeMs = 0L
    private var deferredDown: DeferredPrimaryDown? = null

    private var swipeLogCount = 0
    private var phantomPreventedLogCount = 0

    fun reset() {
        cancelDeferredDown()
        horizontalWheelReleaseCancel?.invoke()
        horizontalWheelReleaseCancel = null
        suppressNextPrimaryUp = false
        primaryPointerDown = false
        twoFingerSwipeActive = false
        swipeAxisLock = SwipeAxisLock.UNDECIDED
        horizontalTouchArmed = false
        horizontalWheelAccumVideoPx = 0f
        accumSwipeDxPx = 0f
        accumSwipeDyPx = 0f
        unpressedTouchPending = false
        pendingDeadAccent = 0
        consumedShortcutKeyCodes.clear()
        lastHandledExtraButtonMask = 0
        lastHandledExtraButtonMs = 0L
    }

    fun isPrimaryPointerDown(): Boolean = primaryPointerDown

    /**
     * Returns true whenever an active drag, two-finger touchpad scroll, or pending gesture
     * needs continued MOVE/UP/CANCEL delivery even if synthetic coordinates drift outside view bounds.
     */
    fun hasActiveGesture(): Boolean =
        primaryPointerDown || twoFingerSwipeActive || horizontalTouchArmed || unpressedTouchPending || deferredDown != null

    fun handleTouchEvent(event: MotionEvent, viewWidth: Int, viewHeight: Int): Boolean {
        return handleTouchEventAtLocalCoords(event, event.x, event.y, viewWidth, viewHeight)
    }

    fun handleTouchEventAtLocalCoords(
        event: MotionEvent,
        localX: Float,
        localY: Float,
        viewWidth: Int,
        viewHeight: Int
    ): Boolean {
        val session = sessionProvider() ?: return false
        if (viewWidth <= 0 || viewHeight <= 0) return false
        val vidW = session.videoWidth
        val vidH = session.videoHeight
        if (vidW <= 0 || vidH <= 0) return false

        val classification = getEventClassification(event)
        val isMouseOrTrackpad = isPointerMouseOrTrackpad(event)

        // Layer 1: Native Android 14–17 touchpad multi-finger gesture classification
        if (classification == CLASSIFICATION_TWO_FINGER_SWIPE) {
            return handleTwoFingerSwipeEvent(
                session = session,
                actionMasked = event.actionMasked,
                localX = localX,
                localY = localY,
                axisScrollX = safeSummedAxisValue(event, AXIS_GESTURE_SCROLL_X_DISTANCE),
                axisScrollY = safeSummedAxisValue(event, AXIS_GESTURE_SCROLL_Y_DISTANCE),
                viewWidth = viewWidth,
                viewHeight = viewHeight,
                vidW = vidW,
                vidH = vidH,
                sourceTag = "class=2F"
            )
        }
        if (classification == CLASSIFICATION_MULTI_FINGER_SWIPE || classification == CLASSIFICATION_PINCH) {
            abortAnyActiveOrPendingTouch(session, localX, localY, viewWidth, viewHeight, vidW, vidH)
            lastScrollTimeMs = clockMs()
            return true
        }

        if (isMouseOrTrackpad) {
            return handleMouseOrTouchpadEvent(
                session = session,
                actionMasked = event.actionMasked,
                buttonState = event.buttonState,
                localX = localX,
                localY = localY,
                viewWidth = viewWidth,
                viewHeight = viewHeight,
                vidW = vidW,
                vidH = vidH
            )
        }

        // Real multi-touch screen path (e.g. convertible touchscreen Googlebook)
        val actionMasked = event.actionMasked
        val scrcpyAction = when (actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> MotionEvent.ACTION_DOWN
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> MotionEvent.ACTION_UP
            MotionEvent.ACTION_MOVE -> MotionEvent.ACTION_MOVE
            MotionEvent.ACTION_CANCEL -> MotionEvent.ACTION_CANCEL
            else -> return false
        }

        val targetIndices = when (actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> listOf(event.actionIndex)
            else -> (0 until event.pointerCount).toList()
        }

        for (idx in targetIndices) {
            val px = if (idx == 0) localX else (localX + (event.getX(idx) - event.x))
            val py = if (idx == 0) localY else (localY + (event.getY(idx) - event.y))
            val (vx, vy) = mapPointToVideo(px, py, viewWidth, viewHeight, vidW, vidH)
            val pointerId = event.getPointerId(idx).toLong()
            if (scrcpyAction == MotionEvent.ACTION_CANCEL) {
                sendCleanTouchCancel(session, pointerId, vx, vy)
            } else {
                val pressure = if (scrcpyAction == MotionEvent.ACTION_UP) 0f else 1f
                session.sendTouch(
                    action = scrcpyAction,
                    pointerId = pointerId,
                    x = vx,
                    y = vy,
                    pressure = pressure,
                    actionButton = 0,
                    buttons = 0
                )
            }
        }
        return true
    }

    /**
     * Pure-data entry point used by both Android MotionEvent path and deterministic JVM unit tests.
     */
    internal fun handleTouchpadAction(
        session: RemoteInputSink,
        actionMasked: Int,
        classification: Int,
        buttonState: Int,
        localX: Float,
        localY: Float,
        viewWidth: Int,
        viewHeight: Int,
        vidW: Int,
        vidH: Int,
        axisScrollX: Float = 0f,
        axisScrollY: Float = 0f
    ): Boolean {
        if (classification == CLASSIFICATION_TWO_FINGER_SWIPE) {
            return handleTwoFingerSwipeEvent(
                session, actionMasked, localX, localY, axisScrollX, axisScrollY,
                viewWidth, viewHeight, vidW, vidH, "class=2F"
            )
        }
        if (classification == CLASSIFICATION_MULTI_FINGER_SWIPE || classification == CLASSIFICATION_PINCH) {
            abortAnyActiveOrPendingTouch(session, localX, localY, viewWidth, viewHeight, vidW, vidH)
            lastScrollTimeMs = clockMs()
            return true
        }
        return handleMouseOrTouchpadEvent(
            session, actionMasked, buttonState, localX, localY, viewWidth, viewHeight, vidW, vidH
        )
    }

    private fun handleTwoFingerSwipeEvent(
        session: RemoteInputSink,
        actionMasked: Int,
        localX: Float,
        localY: Float,
        axisScrollX: Float,
        axisScrollY: Float,
        viewWidth: Int,
        viewHeight: Int,
        vidW: Int,
        vidH: Int,
        sourceTag: String
    ): Boolean {
        val now = clockMs()
        lastScrollTimeMs = now
        // Immediately abort any stray touch that might have started milliseconds before 2nd finger landed
        abortAnyActiveOrPendingTouch(session, localX, localY, viewWidth, viewHeight, vidW, vidH)

        when (actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (horizontalTouchArmed) {
                    finishHorizontalTouchSwipe(session, canceled = true)
                }
                twoFingerSwipeActive = true
                swipeAxisLock = SwipeAxisLock.UNDECIDED
                swipeAnchorX = localX.coerceIn(0f, viewWidth.toFloat())
                swipeAnchorY = localY.coerceIn(0f, viewHeight.toFloat())
                lastSwipeX = localX
                lastSwipeY = localY
                accumSwipeDxPx = 0f
                accumSwipeDyPx = 0f
                if (swipeLogCount < 4) {
                    swipeLogCount++
                    DiagnosticLogBuffer.i(TAG, "Scroll 2 dedos ($sourceTag) -> motor dual vertical/lateral activo")
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (!twoFingerSwipeActive) {
                    twoFingerSwipeActive = true
                    swipeAxisLock = SwipeAxisLock.UNDECIDED
                    swipeAnchorX = localX.coerceIn(0f, viewWidth.toFloat())
                    swipeAnchorY = localY.coerceIn(0f, viewHeight.toFloat())
                    lastSwipeX = localX
                    lastSwipeY = localY
                    accumSwipeDxPx = 0f
                    accumSwipeDyPx = 0f
                }

                val rawDx = localX - lastSwipeX
                val rawDy = localY - lastSwipeY
                lastSwipeX = localX
                lastSwipeY = localY

                val effDx = if (abs(rawDx) > 0.05f) rawDx else -axisScrollX
                val effDy = if (abs(rawDy) > 0.05f) rawDy else -axisScrollY
                if (effDx == 0f && effDy == 0f) return true

                accumSwipeDxPx += effDx
                accumSwipeDyPx += effDy

                // Step 1: Decide dominant axis once total travel crosses 8px (0 events sent before this!)
                if (swipeAxisLock == SwipeAxisLock.UNDECIDED) {
                    val absX = abs(accumSwipeDxPx)
                    val absY = abs(accumSwipeDyPx)
                    if (absX < AXIS_LOCK_THRESHOLD_PX && absY < AXIS_LOCK_THRESHOLD_PX) {
                        return true
                    }
                    swipeAxisLock = if (absX > absY * 1.15f) {
                        SwipeAxisLock.HORIZONTAL_TOUCH_SWIPE
                    } else {
                        SwipeAxisLock.VERTICAL_SCROLL
                    }
                }

                when (swipeAxisLock) {
                    SwipeAxisLock.VERTICAL_SCROLL -> {
                        val (_, vScroll) = convertSwipeDeltaToScroll(0f, effDy, 0f, 0f, viewHeight)
                        if (vScroll != 0f) {
                            val (vx, vy) = mapPointToVideo(swipeAnchorX, swipeAnchorY, viewWidth, viewHeight, vidW, vidH)
                            session.sendScroll(x = vx, y = vy, hScroll = 0f, vScroll = vScroll, buttons = 0)
                        }
                    }

                    SwipeAxisLock.HORIZONTAL_TOUCH_SWIPE -> {
                        // Phone apps (Amazon carousels, ViewPager2, galleries) ignore AXIS_HSCROLL and require
                        // horizontal finger drag. We ONLY arm ACTION_DOWN after total horizontal displacement
                        // exceeds BOTH 14px local AND >= 36px in phone video coordinates (guaranteed past
                        // Android's touchSlop so it can NEVER trigger a product click!).
                        if (!horizontalTouchArmed) {
                            val totalDxVideo = (accumSwipeDxPx / viewWidth.toFloat()) * vidW * HORIZONTAL_SWIPE_GAIN
                            if (abs(accumSwipeDxPx) < HORIZONTAL_ARM_VIEW_PX && abs(totalDxVideo) < MIN_HORIZONTAL_ARM_VIDEO_PX) {
                                return true
                            }
                            armHorizontalTouchSwipe(session, totalDxVideo, viewWidth, viewHeight, vidW, vidH)
                        } else {
                            val stepDxVideo = (effDx / viewWidth.toFloat()) * vidW * HORIZONTAL_SWIPE_GAIN
                            advanceHorizontalTouchSwipe(session, stepDxVideo, vidW)
                        }
                    }

                    SwipeAxisLock.UNDECIDED -> Unit
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val canceled = actionMasked == MotionEvent.ACTION_CANCEL
                if (horizontalTouchArmed) {
                    finishHorizontalTouchSwipe(session, canceled = canceled)
                }
                twoFingerSwipeActive = false
                swipeAxisLock = SwipeAxisLock.UNDECIDED
                accumSwipeDxPx = 0f
                accumSwipeDyPx = 0f
                lastScrollTimeMs = now
            }
        }
        return true
    }

    private fun armHorizontalTouchSwipe(
        session: RemoteInputSink,
        initialDxVideo: Float,
        viewWidth: Int,
        viewHeight: Int,
        vidW: Int,
        vidH: Int
    ) {
        val (rawAnchorVx, anchorVy) = mapPointToVideo(swipeAnchorX, swipeAnchorY, viewWidth, viewHeight, vidW, vidH)
        // Ensure enough horizontal runway in the intended swipe direction
        val margin = (vidW / 12).coerceIn(32, 96)
        val anchorVx = when {
            initialDxVideo < 0f && rawAnchorVx < vidW / 4 -> (vidW * 3) / 4
            initialDxVideo > 0f && rawAnchorVx > (vidW * 3) / 4 -> vidW / 4
            else -> rawAnchorVx.coerceIn(margin, (vidW - margin).coerceAtLeast(margin))
        }
        val guaranteedDx = if (abs(initialDxVideo) < MIN_HORIZONTAL_ARM_VIDEO_PX) {
            if (initialDxVideo < 0f) -MIN_HORIZONTAL_ARM_VIDEO_PX else MIN_HORIZONTAL_ARM_VIDEO_PX
        } else {
            initialDxVideo
        }
        val midVx = (anchorVx + guaranteedDx * 0.5f).toInt().coerceIn(8, (vidW - 9).coerceAtLeast(8))
        val targetVx = (anchorVx + guaranteedDx).coerceIn(8f, (vidW - 9).coerceAtLeast(8).toFloat())

        horizontalTouchArmed = true
        horizontalTouchAnchorVx = anchorVx
        horizontalTouchAnchorVy = anchorVy
        horizontalTouchCurrentVx = targetVx

        // Emit DOWN + 2 immediate MOVE steps past touchSlop in one burst so child items NEVER click!
        session.sendTouch(
            action = MotionEvent.ACTION_DOWN,
            pointerId = ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
            x = anchorVx,
            y = anchorVy,
            pressure = 1f,
            actionButton = 0,
            buttons = 0
        )
        session.sendTouch(
            action = MotionEvent.ACTION_MOVE,
            pointerId = ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
            x = midVx,
            y = anchorVy,
            pressure = 1f,
            actionButton = 0,
            buttons = 0
        )
        session.sendTouch(
            action = MotionEvent.ACTION_MOVE,
            pointerId = ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
            x = targetVx.toInt(),
            y = anchorVy,
            pressure = 1f,
            actionButton = 0,
            buttons = 0
        )
    }

    private fun advanceHorizontalTouchSwipe(session: RemoteInputSink, stepDxVideo: Float, vidW: Int) {
        if (!horizontalTouchArmed || stepDxVideo == 0f) return
        val minEdge = 16f
        val maxEdge = (vidW - 17).coerceAtLeast(32).toFloat()
        var nextVx = horizontalTouchCurrentVx + stepDxVideo

        // If user keeps scrolling past the screen edge on a long carousel, cleanly lift and re-anchor!
        if (nextVx <= minEdge || nextVx >= maxEdge) {
            val clampedEnd = nextVx.coerceIn(minEdge, maxEdge).toInt()
            session.sendTouch(
                action = MotionEvent.ACTION_MOVE,
                pointerId = ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
                x = clampedEnd,
                y = horizontalTouchAnchorVy,
                pressure = 1f,
                actionButton = 0,
                buttons = 0
            )
            session.sendTouch(
                action = MotionEvent.ACTION_UP,
                pointerId = ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
                x = clampedEnd,
                y = horizontalTouchAnchorVy,
                pressure = 0f,
                actionButton = 0,
                buttons = 0
            )
            val reAnchorVx = if (stepDxVideo < 0f) (vidW * 3) / 4 else vidW / 4
            horizontalTouchAnchorVx = reAnchorVx
            nextVx = (reAnchorVx + stepDxVideo).coerceIn(minEdge, maxEdge)
            session.sendTouch(
                action = MotionEvent.ACTION_DOWN,
                pointerId = ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
                x = reAnchorVx,
                y = horizontalTouchAnchorVy,
                pressure = 1f,
                actionButton = 0,
                buttons = 0
            )
        }

        horizontalTouchCurrentVx = nextVx
        session.sendTouch(
            action = MotionEvent.ACTION_MOVE,
            pointerId = ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
            x = nextVx.toInt(),
            y = horizontalTouchAnchorVy,
            pressure = 1f,
            actionButton = 0,
            buttons = 0
        )
    }

    private fun finishHorizontalTouchSwipe(session: RemoteInputSink, canceled: Boolean) {
        if (!horizontalTouchArmed) return
        horizontalTouchArmed = false
        val endX = horizontalTouchCurrentVx.toInt()
        val endY = horizontalTouchAnchorVy
        if (canceled) {
            sendCleanTouchCancel(session, ScrcpyProtocol.POINTER_ID_GENERIC_FINGER, endX, endY)
        } else {
            session.sendTouch(
                action = MotionEvent.ACTION_UP,
                pointerId = ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
                x = endX,
                y = endY,
                pressure = 0f,
                actionButton = 0,
                buttons = 0
            )
        }
    }

    private fun isPointerMouseOrTrackpad(event: MotionEvent): Boolean {
        return event.isFromSource(InputDevice.SOURCE_MOUSE) ||
            event.isFromSource(InputDevice.SOURCE_TOUCHPAD) ||
            event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) ||
            (event.pointerCount > 0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE)
    }

    private fun handleMouseOrTouchpadEvent(
        session: RemoteInputSink,
        actionMasked: Int,
        buttonState: Int,
        localX: Float,
        localY: Float,
        viewWidth: Int,
        viewHeight: Int,
        vidW: Int,
        vidH: Int
    ): Boolean {
        val now = clockMs()
        val useTouchEmulation = emulateTouchProvider()

        // If an unclassified 2-finger swipe is already active, route all remaining MOVE/UP to pure scroll!
        if (twoFingerSwipeActive) {
            if (actionMasked == MotionEvent.ACTION_MOVE ||
                actionMasked == MotionEvent.ACTION_UP ||
                actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                return handleTwoFingerSwipeEvent(
                    session, actionMasked, localX, localY, 0f, 0f,
                    viewWidth, viewHeight, vidW, vidH, "fallback-btn0"
                )
            }
        }

        // Layer 3: Handle ongoing unclassified buttonState==0 discriminator
        if (unpressedTouchPending) {
            when (actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val dx = localX - unpressedDownX
                    val dy = localY - unpressedDownY
                    if ((dx * dx + dy * dy) >= UNPRESSED_SWIPE_SLOP_SQ || (now - lastScrollTimeMs) < POST_SCROLL_UNPRESSED_LOCK_MS) {
                        // Promote cleanly into dual-axis 2-finger scroll without EVER sending ACTION_DOWN!
                        unpressedTouchPending = false
                        twoFingerSwipeActive = true
                        swipeAxisLock = SwipeAxisLock.UNDECIDED
                        accumSwipeDxPx = 0f
                        accumSwipeDyPx = 0f
                        swipeAnchorX = unpressedDownX.coerceIn(0f, viewWidth.toFloat())
                        swipeAnchorY = unpressedDownY.coerceIn(0f, viewHeight.toFloat())
                        lastSwipeX = unpressedDownX
                        lastSwipeY = unpressedDownY
                        return handleTwoFingerSwipeEvent(
                            session, MotionEvent.ACTION_MOVE, localX, localY, 0f, 0f,
                            viewWidth, viewHeight, vidW, vidH, "btn0-promoted"
                        )
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    unpressedTouchPending = false
                    val dx = localX - unpressedDownX
                    val dy = localY - unpressedDownY
                    val moved = (dx * dx + dy * dy) >= UNPRESSED_SWIPE_SLOP_SQ
                    val tooCloseToScroll = (now - lastScrollTimeMs) < POST_SCROLL_UNPRESSED_LOCK_MS
                    if (!moved && !tooCloseToScroll) {
                        // Genuine 1-finger tap on a driver that leaves buttonState==0
                        injectPrimaryDown(session, localX, localY, viewWidth, viewHeight, vidW, vidH, useTouchEmulation)
                        injectPrimaryUp(session, localX, localY, viewWidth, viewHeight, vidW, vidH, useTouchEmulation)
                    } else {
                        logPhantomPrevented("btn0-tap-after-scroll")
                    }
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    unpressedTouchPending = false
                    return true
                }
            }
        }

        when (actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                twoFingerSwipeActive = false
                swipeAxisLock = SwipeAxisLock.UNDECIDED
                val extraMask = buttonState and (
                    MotionEvent.BUTTON_SECONDARY or
                        MotionEvent.BUTTON_TERTIARY or
                        MotionEvent.BUTTON_BACK or
                        MotionEvent.BUTTON_FORWARD
                    )
                if (extraMask != 0) {
                    cancelDeferredDown()
                    if (primaryPointerDown) {
                        primaryPointerDown = false
                        abortSentPrimaryTouch(session, localX, localY, viewWidth, viewHeight, vidW, vidH)
                    }
                    suppressNextPrimaryUp = true
                    val alreadyHandled = (lastHandledExtraButtonMask and extraMask) != 0 &&
                        (now - lastHandledExtraButtonMs) < 50L
                    if (!alreadyHandled) {
                        lastHandledExtraButtonMask = extraMask
                        lastHandledExtraButtonMs = now
                        when {
                            (buttonState and MotionEvent.BUTTON_SECONDARY) != 0 -> session.sendBackOrWake()
                            (buttonState and MotionEvent.BUTTON_TERTIARY) != 0 -> session.sendKeyPress(KeyEvent.KEYCODE_HOME)
                            (buttonState and MotionEvent.BUTTON_BACK) != 0 -> session.sendBackOrWake()
                            (buttonState and MotionEvent.BUTTON_FORWARD) != 0 -> session.sendKeyPress(KeyEvent.KEYCODE_FORWARD)
                        }
                    }
                    return true
                }

                // Layer 2: Unclassified buttonState == 0 on mouse/touchpad -> NEVER emit premature ACTION_DOWN!
                if (buttonState == 0) {
                    cancelDeferredDown()
                    suppressNextPrimaryUp = false
                    if ((now - lastScrollTimeMs) < POST_SCROLL_UNPRESSED_LOCK_MS) {
                        // Immediately treat as continuation of 2-finger scroll (zero clicks!)
                        return handleTwoFingerSwipeEvent(
                            session, MotionEvent.ACTION_DOWN, localX, localY, 0f, 0f,
                            viewWidth, viewHeight, vidW, vidH, "btn0-scroll-cont"
                        )
                    }
                    unpressedTouchPending = true
                    unpressedDownX = localX
                    unpressedDownY = localY
                    unpressedDownTimeMs = now
                    return true
                }

                suppressNextPrimaryUp = false
                if (primaryPointerDown) {
                    primaryPointerDown = false
                    abortSentPrimaryTouch(session, localX, localY, viewWidth, viewHeight, vidW, vidH)
                }

                // Layer 4: Post-scroll staggered-finger disambiguation guard (only active right after scrolling)
                if ((now - lastScrollTimeMs) < POST_SCROLL_CLICK_GUARD_MS) {
                    cancelDeferredDown()
                    var cancelFn: () -> Unit = {}
                    val pending = DeferredPrimaryDown(
                        downTimeMs = now,
                        localX = localX,
                        localY = localY,
                        viewWidth = viewWidth,
                        viewHeight = viewHeight,
                        vidW = vidW,
                        vidH = vidH,
                        useTouchEmulation = useTouchEmulation,
                        cancelTimer = { cancelFn() }
                    )
                    deferredDown = pending
                    cancelFn = postDelayed(DEFER_POST_SCROLL_DOWN_MS, Runnable {
                        val current = deferredDown
                        if (current === pending) {
                            deferredDown = null
                            if (!twoFingerSwipeActive && (clockMs() - lastScrollTimeMs) >= DEFER_POST_SCROLL_DOWN_MS) {
                                primaryPointerDown = true
                                lastPrimaryUseTouchEmulation = current.useTouchEmulation
                                injectPrimaryDown(
                                    session,
                                    current.localX,
                                    current.localY,
                                    current.viewWidth,
                                    current.viewHeight,
                                    current.vidW,
                                    current.vidH,
                                    current.useTouchEmulation
                                )
                            } else {
                                logPhantomPrevented("scroll-arrived-during-defer")
                            }
                        }
                    })
                    return true
                }

                // Normal click outside scroll burst -> 0ms delay!
                primaryPointerDown = true
                lastPrimaryUseTouchEmulation = useTouchEmulation
                injectPrimaryDown(session, localX, localY, viewWidth, viewHeight, vidW, vidH, useTouchEmulation)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (suppressNextPrimaryUp) return true
                val pending = deferredDown
                if (pending != null) {
                    // User is actively dragging with physical button held -> commit immediately
                    val dx = localX - pending.localX
                    val dy = localY - pending.localY
                    if ((dx * dx + dy * dy) >= UNPRESSED_SWIPE_SLOP_SQ) {
                        cancelDeferredDown()
                        primaryPointerDown = true
                        lastPrimaryUseTouchEmulation = pending.useTouchEmulation
                        injectPrimaryDown(
                            session, pending.localX, pending.localY,
                            pending.viewWidth, pending.viewHeight, pending.vidW, pending.vidH,
                            pending.useTouchEmulation
                        )
                    } else {
                        return true
                    }
                }
                if (!primaryPointerDown) return true
                val (vx, vy) = mapPointToVideo(localX, localY, viewWidth, viewHeight, vidW, vidH)
                val pointerId = if (lastPrimaryUseTouchEmulation) {
                    ScrcpyProtocol.POINTER_ID_GENERIC_FINGER
                } else {
                    ScrcpyProtocol.POINTER_ID_MOUSE
                }
                val buttons = if (lastPrimaryUseTouchEmulation) 0 else MotionEvent.BUTTON_PRIMARY
                session.sendTouch(
                    action = MotionEvent.ACTION_MOVE,
                    pointerId = pointerId,
                    x = vx,
                    y = vy,
                    pressure = 1f,
                    actionButton = 0,
                    buttons = buttons
                )
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (suppressNextPrimaryUp) {
                    suppressNextPrimaryUp = false
                    return true
                }
                val pending = deferredDown
                if (pending != null) {
                    cancelDeferredDown()
                    val holdMs = now - pending.downTimeMs
                    val sinceScrollMs = now - lastScrollTimeMs
                    // Micro-tap (<40ms) right after scrolling is a classic staggered 2-finger lift -> suppress!
                    if (holdMs < MIN_POST_SCROLL_TAP_HOLD_MS && sinceScrollMs < POST_SCROLL_CLICK_GUARD_MS) {
                        logPhantomPrevented("micro-tap-${holdMs}ms-after-scroll")
                        return true
                    }
                    // Deliberate click completed cleanly
                    injectPrimaryDown(
                        session, pending.localX, pending.localY,
                        pending.viewWidth, pending.viewHeight, pending.vidW, pending.vidH,
                        pending.useTouchEmulation
                    )
                    injectPrimaryUp(
                        session, localX, localY, viewWidth, viewHeight, vidW, vidH,
                        pending.useTouchEmulation
                    )
                    return true
                }
                if (!primaryPointerDown) return true
                primaryPointerDown = false
                injectPrimaryUp(session, localX, localY, viewWidth, viewHeight, vidW, vidH, lastPrimaryUseTouchEmulation)
                return true
            }

            // Layer 5: True ACTION_CANCEL abort — NEVER turn an OS-canceled touch into a completed click!
            MotionEvent.ACTION_CANCEL -> {
                cancelDeferredDown()
                if (suppressNextPrimaryUp) {
                    suppressNextPrimaryUp = false
                    return true
                }
                if (primaryPointerDown) {
                    primaryPointerDown = false
                    abortSentPrimaryTouch(session, localX, localY, viewWidth, viewHeight, vidW, vidH)
                    logPhantomPrevented("action-cancel-aborted")
                }
                return true
            }

            else -> return false
        }
    }

    private fun cancelDeferredDown() {
        val pending = deferredDown
        deferredDown = null
        pending?.cancelTimer?.invoke()
    }

    private fun abortAnyActiveOrPendingTouch(
        session: RemoteInputSink,
        localX: Float,
        localY: Float,
        viewWidth: Int,
        viewHeight: Int,
        vidW: Int,
        vidH: Int,
        cancelHorizontalScroll: Boolean = true
    ) {
        if (deferredDown != null) {
            cancelDeferredDown()
            logPhantomPrevented("deferred-down-canceled-by-scroll")
        }
        unpressedTouchPending = false
        if (primaryPointerDown) {
            primaryPointerDown = false
            abortSentPrimaryTouch(session, localX, localY, viewWidth, viewHeight, vidW, vidH)
            logPhantomPrevented("active-down-canceled-by-scroll")
        }
        if (cancelHorizontalScroll) {
            horizontalWheelReleaseCancel?.invoke()
            horizontalWheelReleaseCancel = null
            horizontalWheelAccumVideoPx = 0f
            if (horizontalTouchArmed) {
                finishHorizontalTouchSwipe(session, canceled = true)
            }
        }
    }

    private fun abortSentPrimaryTouch(
        session: RemoteInputSink,
        localX: Float,
        localY: Float,
        viewWidth: Int,
        viewHeight: Int,
        vidW: Int,
        vidH: Int
    ) {
        val (vx, vy) = mapPointToVideo(localX, localY, viewWidth, viewHeight, vidW, vidH)
        val pointerId = if (lastPrimaryUseTouchEmulation) {
            ScrcpyProtocol.POINTER_ID_GENERIC_FINGER
        } else {
            ScrcpyProtocol.POINTER_ID_MOUSE
        }
        sendCleanTouchCancel(session, pointerId, vx, vy)
    }

    /**
     * Sends ACTION_CANCEL to abort the gesture in the remote app (guaranteeing onClick() never fires),
     * followed by a zero-pressure ACTION_UP so scrcpy-server's PointersState releases the pointer slot.
     * Android ViewGroups ignore orphan ACTION_UP after ACTION_CANCEL because mFirstTouchTarget is null.
     */
    private fun sendCleanTouchCancel(session: RemoteInputSink, pointerId: Long, vx: Int, vy: Int) {
        session.sendTouch(
            action = MotionEvent.ACTION_CANCEL,
            pointerId = pointerId,
            x = vx,
            y = vy,
            pressure = 0f,
            actionButton = 0,
            buttons = 0
        )
        session.sendTouch(
            action = MotionEvent.ACTION_UP,
            pointerId = pointerId,
            x = vx,
            y = vy,
            pressure = 0f,
            actionButton = 0,
            buttons = 0
        )
    }

    private fun logPhantomPrevented(reason: String) {
        if (phantomPreventedLogCount < 8) {
            phantomPreventedLogCount++
            DiagnosticLogBuffer.i(TAG, "Clic fantasma evitado ($reason)")
        }
    }

    private fun injectPrimaryDown(
        session: RemoteInputSink,
        localX: Float,
        localY: Float,
        viewWidth: Int,
        viewHeight: Int,
        vidW: Int,
        vidH: Int,
        useTouchEmulation: Boolean
    ) {
        val (vx, vy) = mapPointToVideo(localX, localY, viewWidth, viewHeight, vidW, vidH)
        val pointerId = if (useTouchEmulation) {
            ScrcpyProtocol.POINTER_ID_GENERIC_FINGER
        } else {
            ScrcpyProtocol.POINTER_ID_MOUSE
        }
        val actionButton = if (useTouchEmulation) 0 else MotionEvent.BUTTON_PRIMARY
        val buttons = if (useTouchEmulation) 0 else MotionEvent.BUTTON_PRIMARY

        session.sendTouch(
            action = MotionEvent.ACTION_DOWN,
            pointerId = pointerId,
            x = vx,
            y = vy,
            pressure = 1f,
            actionButton = actionButton,
            buttons = buttons
        )
    }

    private fun injectPrimaryUp(
        session: RemoteInputSink,
        localX: Float,
        localY: Float,
        viewWidth: Int,
        viewHeight: Int,
        vidW: Int,
        vidH: Int,
        useTouchEmulation: Boolean
    ) {
        val (vx, vy) = mapPointToVideo(localX, localY, viewWidth, viewHeight, vidW, vidH)
        val pointerId = if (useTouchEmulation) {
            ScrcpyProtocol.POINTER_ID_GENERIC_FINGER
        } else {
            ScrcpyProtocol.POINTER_ID_MOUSE
        }
        val actionButton = if (useTouchEmulation) 0 else MotionEvent.BUTTON_PRIMARY
        session.sendTouch(
            action = MotionEvent.ACTION_UP,
            pointerId = pointerId,
            x = vx,
            y = vy,
            pressure = 0f,
            actionButton = actionButton,
            buttons = 0
        )
    }

    fun handleGenericMotionEvent(event: MotionEvent, viewWidth: Int, viewHeight: Int): Boolean {
        return handleGenericMotionEventAtLocalCoords(event, event.x, event.y, viewWidth, viewHeight)
    }

    fun handleGenericMotionEventAtLocalCoords(
        event: MotionEvent,
        localX: Float,
        localY: Float,
        viewWidth: Int,
        viewHeight: Int
    ): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_SCROLL -> {
                return handleScrollEvent(event, localX, localY, viewWidth, viewHeight)
            }

            MotionEvent.ACTION_HOVER_MOVE -> {
                val session = sessionProvider() ?: return false
                if (viewWidth <= 0 || viewHeight <= 0) return false
                val vidW = session.videoWidth
                val vidH = session.videoHeight
                if (vidW <= 0 || vidH <= 0) return false
                val (vx, vy) = mapPointToVideo(localX, localY, viewWidth, viewHeight, vidW, vidH)
                session.sendTouch(
                    action = MotionEvent.ACTION_HOVER_MOVE,
                    pointerId = ScrcpyProtocol.POINTER_ID_MOUSE,
                    x = vx,
                    y = vy,
                    width = vidW,
                    height = vidH,
                    pressure = 0f,
                    actionButton = 0,
                    buttons = 0
                )
                return true
            }

            MotionEvent.ACTION_BUTTON_PRESS -> {
                val session = sessionProvider() ?: return false
                val actionBtn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) event.actionButton else 0
                val handledMask = actionBtn and (
                    MotionEvent.BUTTON_SECONDARY or
                        MotionEvent.BUTTON_TERTIARY or
                        MotionEvent.BUTTON_BACK or
                        MotionEvent.BUTTON_FORWARD
                    )
                if (handledMask == 0) return false
                val now = clockMs()
                val alreadyHandled = (lastHandledExtraButtonMask and handledMask) != 0 &&
                    (now - lastHandledExtraButtonMs) < 50L
                if (!alreadyHandled) {
                    lastHandledExtraButtonMask = handledMask
                    lastHandledExtraButtonMs = now
                    when (actionBtn) {
                        MotionEvent.BUTTON_SECONDARY -> session.sendBackOrWake()
                        MotionEvent.BUTTON_TERTIARY -> session.sendKeyPress(KeyEvent.KEYCODE_HOME)
                        MotionEvent.BUTTON_BACK -> session.sendBackOrWake()
                        MotionEvent.BUTTON_FORWARD -> session.sendKeyPress(KeyEvent.KEYCODE_FORWARD)
                    }
                }
                return true
            }

            MotionEvent.ACTION_BUTTON_RELEASE -> {
                val actionBtn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) event.actionButton else 0
                if ((actionBtn and (MotionEvent.BUTTON_BACK or MotionEvent.BUTTON_FORWARD)) != 0) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Handles mouse wheel and ACTION_SCROLL touchpad events, automatically canceling any
     * deferred accidental touch that arrived just before the scroll event.
     */
    fun handleScrollEvent(
        event: MotionEvent,
        localX: Float,
        localY: Float,
        viewWidth: Int,
        viewHeight: Int
    ): Boolean {
        val session = sessionProvider() ?: return false
        if (viewWidth <= 0 || viewHeight <= 0) return false
        val vidW = session.videoWidth
        val vidH = session.videoHeight
        if (vidW <= 0 || vidH <= 0) return false

        val rawH = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
        val rawV = event.getAxisValue(MotionEvent.AXIS_VSCROLL).let { v ->
            if (v != 0f) v else event.getAxisValue(MotionEvent.AXIS_SCROLL)
        }
        return handleScrollValues(session, rawH, rawV, localX, localY, viewWidth, viewHeight, vidW, vidH)
    }

    internal fun handleScrollValues(
        session: RemoteInputSink,
        rawH: Float,
        rawV: Float,
        localX: Float,
        localY: Float,
        viewWidth: Int,
        viewHeight: Int,
        vidW: Int,
        vidH: Int
    ): Boolean {
        if (rawH == 0f && rawV == 0f) return false

        lastScrollTimeMs = clockMs()
        val isDominantHorizontal = abs(rawH) > abs(rawV) * 1.15f
        abortAnyActiveOrPendingTouch(
            session, localX, localY, viewWidth, viewHeight, vidW, vidH,
            cancelHorizontalScroll = !isDominantHorizontal
        )

        // In phone app & mirror modes (Amazon, Instagram, Play Store), horizontal carousels & ViewPager2
        // ignore mouse AXIS_HSCROLL. Drive them with our continuous, click-proof horizontal finger!
        if (isDominantHorizontal) {
            // In Android MotionEvent, positive AXIS_HSCROLL scrolls right -> finger drags LEFT (dx < 0)
            val stepDxVideo = -scaleScrollDelta(rawH) * HORIZONTAL_WHEEL_VIDEO_PX_PER_UNIT
            horizontalWheelReleaseCancel?.invoke()
            if (!horizontalTouchArmed) {
                swipeAnchorX = localX.coerceIn(0f, viewWidth.toFloat())
                swipeAnchorY = localY.coerceIn(0f, viewHeight.toFloat())
                horizontalWheelAccumVideoPx += stepDxVideo
                if (abs(horizontalWheelAccumVideoPx) >= MIN_HORIZONTAL_ARM_VIDEO_PX) {
                    val armDx = horizontalWheelAccumVideoPx
                    horizontalWheelAccumVideoPx = 0f
                    armHorizontalTouchSwipe(session, armDx, viewWidth, viewHeight, vidW, vidH)
                }
            } else {
                advanceHorizontalTouchSwipe(session, stepDxVideo, vidW)
            }
            horizontalWheelReleaseCancel = postDelayed(HORIZONTAL_WHEEL_RELEASE_MS, Runnable {
                horizontalWheelReleaseCancel = null
                horizontalWheelAccumVideoPx = 0f
                if (horizontalTouchArmed) {
                    finishHorizontalTouchSwipe(session, canceled = false)
                }
            })
            return true
        }

        // Release any lingering horizontal finger if user switched immediately to vertical scroll
        if (horizontalTouchArmed) {
            horizontalWheelReleaseCancel?.invoke()
            horizontalWheelReleaseCancel = null
            horizontalWheelAccumVideoPx = 0f
            finishHorizontalTouchSwipe(session, canceled = false)
        }

        val scaledH = scaleScrollDelta(rawH)
        val scaledV = scaleScrollDelta(rawV)
        val (vx, vy) = mapPointToVideo(localX, localY, viewWidth, viewHeight, vidW, vidH)
        session.sendScroll(
            x = vx,
            y = vy,
            hScroll = scaledH,
            vScroll = scaledV,
            buttons = 0
        )
        return true
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        val session = sessionProvider() ?: return false
        val keyCode = event.keyCode
        val isDown = event.action == KeyEvent.ACTION_DOWN
        val ctrl = event.isCtrlPressed
        val hasLeftAltBit = (event.metaState and KeyEvent.META_ALT_LEFT_ON) != 0
        val hasRightAltBit = (event.metaState and KeyEvent.META_ALT_RIGHT_ON) != 0
        val leftAlt = hasLeftAltBit || (event.isAltPressed && !hasRightAltBit)

        if (keyCode in consumedShortcutKeyCodes) {
            if (event.action == KeyEvent.ACTION_UP) {
                consumedShortcutKeyCodes.remove(keyCode)
                return true
            }
            if (isDown && event.repeatCount > 0) {
                return true
            }
        }

        if (isDown && event.repeatCount == 0) {
            if (ctrl && !leftAlt && !hasRightAltBit) {
                when (keyCode) {
                    KeyEvent.KEYCODE_C -> {
                        consumedShortcutKeyCodes.add(keyCode)
                        onCopyRequested(false)
                        return true
                    }

                    KeyEvent.KEYCODE_X -> {
                        consumedShortcutKeyCodes.add(keyCode)
                        onCopyRequested(true)
                        return true
                    }

                    KeyEvent.KEYCODE_V -> {
                        consumedShortcutKeyCodes.add(keyCode)
                        onPasteRequested()
                        return true
                    }
                }
            }
            if (leftAlt && !ctrl) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        consumedShortcutKeyCodes.add(keyCode)
                        session.sendBackOrWake()
                        return true
                    }

                    KeyEvent.KEYCODE_H -> {
                        consumedShortcutKeyCodes.add(keyCode)
                        session.sendKeyPress(KeyEvent.KEYCODE_HOME)
                        return true
                    }

                    KeyEvent.KEYCODE_S -> {
                        consumedShortcutKeyCodes.add(keyCode)
                        session.sendKeyPress(KeyEvent.KEYCODE_APP_SWITCH)
                        return true
                    }

                    KeyEvent.KEYCODE_R -> {
                        consumedShortcutKeyCodes.add(keyCode)
                        session.rotateDevice()
                        return true
                    }

                    KeyEvent.KEYCODE_N -> {
                        consumedShortcutKeyCodes.add(keyCode)
                        session.expandNotifications()
                        return true
                    }

                    KeyEvent.KEYCODE_O -> {
                        consumedShortcutKeyCodes.add(keyCode)
                        onTogglePhoneScreenShortcut()
                        return true
                    }
                }
            }
        }

        if (isDown && NON_TEXT_KEYCODES.contains(keyCode)) {
            pendingDeadAccent = 0
        }

        // Handle printable characters + Spanish dead-key accent composition (´ + a -> á, ¨ + u -> ü)
        // Allow META_ALT_RIGHT_ON (AltGr) for Spanish symbols (@, #, €, \, |, ~, [, ], {, }).
        if (!ctrl && !leftAlt && !event.isMetaPressed && !NON_TEXT_KEYCODES.contains(keyCode)) {
            val rawUnicode = event.unicodeChar
            if ((rawUnicode and KeyCharacterMap.COMBINING_ACCENT) != 0) {
                if (isDown) {
                    pendingDeadAccent = rawUnicode and KeyCharacterMap.COMBINING_ACCENT_MASK
                }
                return true
            }
            if (rawUnicode >= 0x20 && rawUnicode != 0x7F) {
                if (isDown) {
                    val composed = composeWithDeadAccent(pendingDeadAccent, rawUnicode)
                    pendingDeadAccent = 0
                    val text = String(Character.toChars(composed))
                    session.sendText(text)
                }
                return true
            }
        }

        if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
            session.sendKey(event.action, keyCode, event.repeatCount, event.metaState)
            return true
        }
        return false
    }

    companion object {
        private const val TAG = "DesktopInputMapper"

        // Android 14 (API 34) MotionEvent touchpad gesture classification constants
        const val CLASSIFICATION_NONE = 0
        const val CLASSIFICATION_TWO_FINGER_SWIPE = 3
        const val CLASSIFICATION_MULTI_FINGER_SWIPE = 4
        const val CLASSIFICATION_PINCH = 5

        // Android 14 (API 34) touchpad gesture scroll distance axes
        const val AXIS_GESTURE_SCROLL_X_DISTANCE = 50
        const val AXIS_GESTURE_SCROLL_Y_DISTANCE = 51

        private const val UNPRESSED_SWIPE_SLOP_SQ = 36f // 6px movement promotes buttonState==0 to pure scroll
        private const val AXIS_LOCK_THRESHOLD_PX = 8f
        private const val HORIZONTAL_ARM_VIEW_PX = 14f
        private const val MIN_HORIZONTAL_ARM_VIDEO_PX = 36f // Strictly > Android touchSlop (~24px) so onClick NEVER fires
        private const val HORIZONTAL_SWIPE_GAIN = 1.25f
        private const val HORIZONTAL_WHEEL_VIDEO_PX_PER_UNIT = 56f
        private const val HORIZONTAL_WHEEL_RELEASE_MS = 95L
        private const val POST_SCROLL_UNPRESSED_LOCK_MS = 350L
        private const val POST_SCROLL_CLICK_GUARD_MS = 220L
        private const val DEFER_POST_SCROLL_DOWN_MS = 45L
        private const val MIN_POST_SCROLL_TAP_HOLD_MS = 40L

        private fun defaultMainThreadScheduler(): (Long, Runnable) -> (() -> Unit) {
            val handler = Handler(Looper.getMainLooper())
            return { delayMs, action ->
                handler.postDelayed(action, delayMs)
                val cancel: () -> Unit = { handler.removeCallbacks(action) }
                cancel
            }
        }

        private fun getEventClassification(event: MotionEvent): Int {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    event.classification
                } catch (_: Throwable) {
                    CLASSIFICATION_NONE
                }
            } else {
                CLASSIFICATION_NONE
            }
        }

        private fun safeSummedAxisValue(event: MotionEvent, axis: Int): Float {
        var total = 0f
        val hist = event.historySize
        for (h in 0 until hist) {
            total += try {
                event.getHistoricalAxisValue(axis, h)
            } catch (_: Exception) {
                0f
            }
        }
        total += safeAxisValue(event, axis)
        return total
    }

    private fun safeAxisValue(event: MotionEvent, axis: Int): Float {
            return try {
                event.getAxisValue(axis)
            } catch (_: Throwable) {
                0f
            }
        }

        private val NON_TEXT_KEYCODES = setOf(
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DEL,
            KeyEvent.KEYCODE_FORWARD_DEL,
            KeyEvent.KEYCODE_TAB,
            KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_BACK
        )

        fun composeWithDeadAccent(deadAccent: Int, charCode: Int): Int {
            if (deadAccent == 0) return charCode
            val combined = try {
                KeyCharacterMap.getDeadChar(deadAccent, charCode)
            } catch (_: Throwable) {
                0
            }
            return if (combined != 0) combined else charCode
        }

        /**
         * Converts Android 14–17 CLASSIFICATION_TWO_FINGER_SWIPE pixel deltas (or gesture axes)
         * into silky-smooth scrcpy scroll units (hScroll, vScroll) that respect Googlebook OS's
         * natural/reverse scroll preference and preserve touchpad fling momentum.
         */
        fun convertSwipeDeltaToScroll(
            dxPx: Float,
            dyPx: Float,
            axisScrollX: Float,
            axisScrollY: Float,
            viewHeight: Int
        ): Pair<Float, Float> {
            // Scale pixels-per-notch gently with window height (~46px on a 1000px window)
            val pxPerNotch = (viewHeight.coerceIn(480, 1800) / 22f).coerceIn(28f, 72f)
            val rawV = when {
                abs(dyPx) > 0.05f -> dyPx / pxPerNotch
                abs(axisScrollY) > 0.05f -> -axisScrollY / pxPerNotch
                else -> 0f
            }
            val rawH = when {
                abs(dxPx) > 0.05f -> -dxPx / pxPerNotch
                abs(axisScrollX) > 0.05f -> axisScrollX / pxPerNotch
                else -> 0f
            }
            return rawH.coerceIn(-12f, 12f) to rawV.coerceIn(-12f, 12f)
        }

        /**
         * Amplifies small fractional wheel/touchpad ACTION_SCROLL ticks while keeping discrete
         * mouse wheel notches crisp and clamped inside scrcpy's [-16, 16] wire range.
         */
        fun scaleScrollDelta(raw: Float): Float {
            if (raw == 0f) return 0f
            val mag = abs(raw)
            val scaled = when {
                mag < 0.15f -> raw * 4.5f
                mag < 0.8f -> raw * 2.5f
                else -> raw * 1.4f
            }
            return scaled.coerceIn(-14f, 14f)
        }

        fun mapPointToVideo(
            x: Float,
            y: Float,
            viewW: Int,
            viewH: Int,
            videoW: Int,
            videoH: Int
        ): Pair<Int, Int> {
            val clampedX = x.coerceIn(0f, viewW.toFloat())
            val clampedY = y.coerceIn(0f, viewH.toFloat())
            val vx = ((clampedX / viewW.toFloat()) * videoW).toInt().coerceIn(0, (videoW - 1).coerceAtLeast(0))
            val vy = ((clampedY / viewH.toFloat()) * videoH).toInt().coerceIn(0, (videoH - 1).coerceAtLeast(0))
            return vx to vy
        }

        fun computeAspectFitSize(
            containerW: Int,
            containerH: Int,
            videoW: Int,
            videoH: Int
        ): Pair<Int, Int> {
            if (containerW <= 0 || containerH <= 0 || videoW <= 0 || videoH <= 0) {
                return containerW.coerceAtLeast(1) to containerH.coerceAtLeast(1)
            }
            val containerRatio = containerW.toFloat() / containerH.toFloat()
            val videoRatio = videoW.toFloat() / videoH.toFloat()
            return if (containerRatio > videoRatio) {
                val fitH = containerH
                val fitW = (containerH * videoRatio).toInt().coerceIn(1, containerW)
                fitW to fitH
            } else {
                val fitW = containerW
                val fitH = (containerW / videoRatio).toInt().coerceIn(1, containerH)
                fitW to fitH
            }
        }
    }
}
