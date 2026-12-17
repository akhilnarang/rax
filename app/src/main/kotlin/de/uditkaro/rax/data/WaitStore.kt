package de.uditkaro.rax.data

import android.content.Context
import de.uditkaro.rax.rex.WaitMemory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * The waits each host knows of, kept across restarts of the app, so that a program that already
 * waited does not alert again. A read sees every save before it, which a host that is made again
 * for the same saved host needs.
 */
class WaitStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("waits", Context.MODE_PRIVATE)

    fun forHost(hostId: String): WaitMemory = object : WaitMemory {
        override suspend fun load(): Map<String, Map<String, String>> = withContext(Dispatchers.IO) {
            prefs.getString(hostId, null)
                ?.let { runCatching { Json.decodeFromString<Map<String, Map<String, String>>>(it) }.getOrNull() }
                .orEmpty()
        }

        override fun save(waits: Map<String, Map<String, String>>) {
            val editor = prefs.edit()
            if (waits.isEmpty()) editor.remove(hostId) else editor.putString(hostId, Json.encodeToString(waits))
            editor.apply()
        }
    }

    /** Forgets the hosts that are not in [ids]. */
    fun retain(ids: Set<String>) {
        val gone = prefs.all.keys - ids
        if (gone.isEmpty()) return
        val editor = prefs.edit()
        gone.forEach(editor::remove)
        editor.apply()
    }
}
