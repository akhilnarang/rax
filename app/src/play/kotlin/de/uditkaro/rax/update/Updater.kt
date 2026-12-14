package de.uditkaro.rax.update

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Google Play updates this build, so Rax offers no updates of its own. */
class Updater(app: Application, scope: CoroutineScope) {
    val state: StateFlow<UpdateState> = MutableStateFlow(UpdateState.None)

    fun install() = Unit
}
