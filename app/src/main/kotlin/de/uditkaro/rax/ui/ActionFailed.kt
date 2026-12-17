package de.uditkaro.rax.ui

import android.content.Context
import android.widget.Toast
import de.uditkaro.rax.AppGraph
import de.uditkaro.rax.R
import de.uditkaro.rax.rex.RexException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Tells the user that an action on Rex failed, and whether the connection was the cause. */
fun showActionFailed(context: Context, e: Exception) {
    val offline = e is RexException && e.replyLost
    Toast.makeText(context, if (offline) R.string.action_failed_offline else R.string.action_failed, Toast.LENGTH_SHORT).show()
}

/**
 * Runs an action on Rex that the user asked for. It goes on after the screen that started it left, so a
 * failure shows as a toast.
 */
fun AppGraph.runAction(block: suspend () -> Unit) {
    scope.launch(Dispatchers.Main) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showActionFailed(app, e)
        }
    }
}
