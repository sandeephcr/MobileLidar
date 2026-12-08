package com.polecheck.scan

import android.opengl.GLES20
import android.util.Log

/** Tiny GLES 2.0 helpers shared by the scan renderer and the point-cloud viewer. */
object Gl {
  fun program(vs: String, fs: String): Int {
    val p = GLES20.glCreateProgram()
    GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
    GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
    GLES20.glLinkProgram(p)
    val ok = IntArray(1)
    GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
    if (ok[0] == 0) Log.e("Gl", "link failed: " + GLES20.glGetProgramInfoLog(p))
    return p
  }

  private fun shader(type: Int, src: String): Int {
    val s = GLES20.glCreateShader(type)
    GLES20.glShaderSource(s, src)
    GLES20.glCompileShader(s)
    val ok = IntArray(1)
    GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
    if (ok[0] == 0) Log.e("Gl", "compile failed: " + GLES20.glGetShaderInfoLog(s))
    return s
  }

  /** Coloured points: position (vec3) + colour (normalised ubyte4). */
  const val POINTS_VS = """
    uniform mat4 u_Mvp;
    uniform float u_Size;
    attribute vec3 a_Pos;
    attribute vec4 a_Color;
    varying vec4 v_Color;
    void main() {
      gl_Position = u_Mvp * vec4(a_Pos, 1.0);
      gl_PointSize = u_Size;
      v_Color = a_Color;
    }"""
  const val POINTS_FS = """
    precision mediump float;
    varying vec4 v_Color;
    void main() { gl_FragColor = v_Color; }"""
}
