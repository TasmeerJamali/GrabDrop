package app.grabdrop.beam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.core.content.ContextCompat
import kotlin.math.max

/**
 * What the camera sees, filling the view without stretching (the edges are cropped, as a camera app
 * does), so the receiving phone can be pointed at the beam. A plain TextureView fed by CameraX's
 * Preview, without the camera-view library.
 *
 * The camera rotates its output to the phone's natural (upright) orientation itself; this only undoes
 * the stretch to the view's shape and turns the picture back when the screen itself is turned.
 */
@SuppressLint("ViewConstructor")
class LivePreview(context: Context) : TextureView(context), Preview.SurfaceProvider {
    private val main = ContextCompat.getMainExecutor(context)
    private var pending: SurfaceRequest? = null
    private var bufferWidth = 0
    private var bufferHeight = 0
    private var rotation = 0

    init {
        surfaceTextureListener = object : SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) = provide()
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = fit()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
    }

    override fun onSurfaceRequested(request: SurfaceRequest) {
        pending?.willNotProvideSurface()
        pending = request
        bufferWidth = request.resolution.width
        bufferHeight = request.resolution.height
        request.setTransformationInfoListener(main) { info ->
            rotation = info.rotationDegrees
            fit()
        }
        provide()
    }

    private fun provide() {
        val request = pending ?: return
        val st = surfaceTexture ?: return
        pending = null
        st.setDefaultBufferSize(bufferWidth, bufferHeight)
        val surface = Surface(st)
        request.provideSurface(surface, main) { surface.release() }
        fit()
    }

    private fun fit() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || bufferWidth <= 0) return
        // The upright picture's shape on the screen as it is held now ([rotation] is CameraX's turn from
        // the camera's buffer to this screen).
        val imageW = (if (rotation % 180 != 0) bufferHeight else bufferWidth).toFloat()
        val imageH = (if (rotation % 180 != 0) bufferWidth else bufferHeight).toFloat()
        val m = Matrix()
        val turn = turnOfDisplay()
        if (turn != 0) {
            // The camera turned its picture upright for the phone held naturally, not for the turned
            // screen: turn it back about the centre, and swap the stretch so it fills the view again.
            m.postRotate(-turn.toFloat(), w / 2, h / 2)
            if (turn % 180 != 0) m.postScale(w / h, h / w, w / 2, h / 2)
        }
        // Undo the stretch to the view's shape, then fill it (cropping the overflow).
        val scale = max(w / imageW, h / imageH)
        m.postScale(imageW * scale / w, imageH * scale / h, w / 2, h / 2)
        setTransform(m)
    }

    @Suppress("DEPRECATION")
    private fun turnOfDisplay(): Int = when (display?.rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }
}
