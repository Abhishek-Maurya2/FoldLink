package com.foldlink.app.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.foldlink.app.input.DesktopInputMapper

/**
 * Hardware-composited TextureView rendering the remote scrcpy video stream.
 *
 * Uses TextureView (instead of SurfaceView) so multiple simultaneous freeform windows
 * on Googlebook OS composite cleanly in the View/Compose hierarchy without punching
 * SurfaceFlinger holes or shading/blacking out background windows when a 2nd or 3rd
 * app window opens (fixes F2).
 */
@SuppressLint("ViewConstructor")
class InteractivePhoneSurfaceView(
    context: Context,
    private val inputMapper: DesktopInputMapper,
    private val onSurfaceReady: (Surface) -> Unit,
    private val onSurfaceGone: () -> Unit
) : TextureView(context), TextureView.SurfaceTextureListener {

    private var boundSurface: Surface? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        isOpaque = true
        surfaceTextureListener = this
    }

    fun currentSurface(): Surface? = boundSurface?.takeIf { it.isValid }

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        releaseBoundSurface()
        val surf = Surface(surfaceTexture)
        boundSurface = surf
        requestFocus()
        onSurfaceReady(surf)
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        val surf = boundSurface
        if (surf != null && surf.isValid) {
            onSurfaceReady(surf)
        } else {
            val recreated = Surface(surfaceTexture)
            boundSurface = recreated
            onSurfaceReady(recreated)
        }
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        onSurfaceGone()
        releaseBoundSurface()
        return true
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
        // Frame rendered cleanly inside the TextureView layer
    }

    private fun releaseBoundSurface() {
        val old = boundSurface
        boundSurface = null
        try {
            old?.release()
        } catch (_: Exception) {
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && !hasFocus()) {
            requestFocus()
        }
        return inputMapper.handleTouchEvent(event, width, height) || super.onTouchEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return inputMapper.handleGenericMotionEvent(event, width, height) || super.onGenericMotionEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        return inputMapper.handleKeyEvent(event) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        return inputMapper.handleKeyEvent(event) || super.onKeyUp(keyCode, event)
    }
}

/**
 * Renders the hardware-decoded video TextureView preserving EXACT aspect ratio inside any
 * Googlebook OS window size (both portrait-in-wide and landscape-in-tall) so click
 * coordinates always align 1:1 with the remote phone screen without distortion.
 */
@Composable
fun PhoneVideoSurface(
    videoWidth: Int,
    videoHeight: Int,
    inputMapper: DesktopInputMapper,
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onSurfaceViewRef: (InteractivePhoneSurfaceView) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val videoRatio = if (videoWidth > 0 && videoHeight > 0) {
        (videoWidth.toFloat() / videoHeight.toFloat()).coerceIn(0.15f, 6.5f)
    } else {
        9f / 16f
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        val boxW = maxWidth.value.coerceAtLeast(1f)
        val boxH = maxHeight.value.coerceAtLeast(1f)
        val boxRatio = boxW / boxH

        val surfaceMod = if (boxRatio > videoRatio) {
            Modifier
                .fillMaxHeight()
                .aspectRatio(videoRatio, matchHeightConstraintsFirst = true)
        } else {
            Modifier
                .fillMaxWidth()
                .aspectRatio(videoRatio, matchHeightConstraintsFirst = false)
        }

        AndroidView(
            modifier = surfaceMod,
            factory = { ctx ->
                InteractivePhoneSurfaceView(
                    context = ctx,
                    inputMapper = inputMapper,
                    onSurfaceReady = onSurfaceAvailable,
                    onSurfaceGone = onSurfaceDestroyed
                ).also(onSurfaceViewRef)
            },
            update = { view ->
                onSurfaceViewRef(view)
            }
        )
    }
}
