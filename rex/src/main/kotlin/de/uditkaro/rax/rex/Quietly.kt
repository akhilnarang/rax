package de.uditkaro.rax.rex

import kotlinx.coroutines.CancellationException

/** Runs [block] and drops its failure, for a step whose failure changes nothing that follows. */
internal inline fun quietly(block: () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
    }
}
