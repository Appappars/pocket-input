package dev.pocketinput.ui.pointer.spatial

import android.opengl.GLES11Ext
import android.opengl.GLES20
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

internal class SpatialCameraPreview {
    private val viewport = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val positions = floats(viewport.size).apply {
        put(viewport)
        rewind()
    }
    private val cameraCoordinates = FloatArray(viewport.size)
    private val texCoordinates = floats(viewport.size)
    private var coordinatesReady = false
    val texture: Int
    private val program: Int
    private val xy: Int
    private val uv: Int

    init {
        val id = IntArray(1)
        GLES20.glGenTextures(1, id, 0)
        texture = id[0]
        check(texture != 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, id, 0)
        check(id[0] == GLES20.GL_TRUE)
        xy = GLES20.glGetAttribLocation(program, "position")
        uv = GLES20.glGetAttribLocation(program, "texCoord")
        check(xy >= 0 && uv >= 0)
        GLES20.glUseProgram(program)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "cameraTexture"), 0)
    }

    fun draw(frame: Frame) {
        if (!coordinatesReady || frame.hasDisplayGeometryChanged()) {
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                viewport,
                Coordinates2d.TEXTURE_NORMALIZED,
                cameraCoordinates,
            )
            texCoordinates.clear()
            texCoordinates.put(cameraCoordinates)
            texCoordinates.rewind()
            coordinatesReady = true
        }
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glVertexAttribPointer(xy, 2, GLES20.GL_FLOAT, false, 0, positions)
        GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 0, texCoordinates)
        GLES20.glEnableVertexAttribArray(xy)
        GLES20.glEnableVertexAttribArray(uv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(xy)
        GLES20.glDisableVertexAttribArray(uv)
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE)
        return shader
    }

    private companion object {
        fun floats(size: Int): FloatBuffer = ByteBuffer.allocateDirect(size * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        const val VERTEX = """
            attribute vec2 position;
            attribute vec2 texCoord;
            varying vec2 texturePoint;
            void main() {
                gl_Position = vec4(position, 0.0, 1.0);
                texturePoint = texCoord;
            }
        """
        const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 texturePoint;
            uniform samplerExternalOES cameraTexture;
            void main() {
                gl_FragColor = texture2D(cameraTexture, texturePoint);
            }
        """
    }
}
