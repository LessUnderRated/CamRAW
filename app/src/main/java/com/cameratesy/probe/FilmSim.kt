package com.cameratesy.probe

/** Maker colour looks (film simulations). Index 0 = none. Shader parameters live in final.frag. */
object FilmSim {
    val ids = listOf("")
    val names = listOf("NONE")
    fun index(id: String) = ids.indexOf(id).coerceAtLeast(0)
}
