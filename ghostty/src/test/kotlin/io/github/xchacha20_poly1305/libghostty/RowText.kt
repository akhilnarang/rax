package io.github.xchacha20_poly1305.libghostty

/** The text of [row], without the blanks at its end. */
internal fun GhosttyRenderState.text(row: Int): String = buildString {
    for (col in 0 until columns) {
        val length = textLength(col, row)
        append(if (length == 0) ' ' else String(rowText(row), textOffset(col, row), length))
    }
}.trimEnd()
