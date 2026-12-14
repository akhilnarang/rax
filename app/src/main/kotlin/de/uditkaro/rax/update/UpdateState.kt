package de.uditkaro.rax.update

/** A preview build on GitHub, numbered like the version code it carries. */
data class Release(val number: Int, val apkUrl: String, val size: Long)

sealed interface UpdateState {
    data object None : UpdateState

    /** [failed] says what went wrong the last time the user tried it. */
    data class Available(val release: Release, val failed: Failure? = null) : UpdateState

    data class Downloading(val release: Release, val progress: Float) : UpdateState

    /** Downloaded, and Android installs it, after asking the user if it must. */
    data class Installing(val release: Release) : UpdateState
}

enum class Failure { Download, Install }
