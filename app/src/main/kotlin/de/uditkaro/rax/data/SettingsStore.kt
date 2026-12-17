package de.uditkaro.rax.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

enum class Appearance { System, Light, Dark }

data class Settings(
    val appearance: Appearance = Appearance.System,
    val lightThemeId: String? = null,
    val darkThemeId: String? = null,
    val fontId: String = DEFAULT_FONT,
    val fontSize: Float = DEFAULT_FONT_SIZE,
    val backgroundAlerts: Boolean = false,
    /** Tailnet hosts go through the Tailscale app on the phone, and Rax runs no Tailscale node of its own. */
    val tailscaleApp: Boolean = false,
    /** On a wide screen, the list next to an open tab is out of sight. */
    val listHidden: Boolean = false,
) {
    companion object {
        const val DEFAULT_FONT = "paper-mono"
        const val DEFAULT_FONT_SIZE = 13f
        val FONT_SIZES = 9f..24f
    }
}

private val Context.settingsData: DataStore<Preferences> by preferencesDataStore(name = "settings")

class SettingsStore(context: Context) {
    private val data = context.applicationContext.settingsData

    private object Keys {
        val appearance = stringPreferencesKey("appearance")
        val lightTheme = stringPreferencesKey("light_theme")
        val darkTheme = stringPreferencesKey("dark_theme")
        val font = stringPreferencesKey("font")
        val fontSize = floatPreferencesKey("font_size")
        val backgroundAlerts = booleanPreferencesKey("background_alerts")
        val tailscaleApp = booleanPreferencesKey("tailscale_app")
        val listHidden = booleanPreferencesKey("list_hidden")
    }

    val settings: Flow<Settings> = data.data.map { p ->
        Settings(
            appearance = p[Keys.appearance]?.let { name -> Appearance.entries.firstOrNull { it.name == name } }
                ?: Appearance.System,
            lightThemeId = p[Keys.lightTheme],
            darkThemeId = p[Keys.darkTheme],
            fontId = p[Keys.font] ?: Settings.DEFAULT_FONT,
            fontSize = (p[Keys.fontSize] ?: Settings.DEFAULT_FONT_SIZE)
                .coerceIn(Settings.FONT_SIZES.start, Settings.FONT_SIZES.endInclusive),
            backgroundAlerts = p[Keys.backgroundAlerts] ?: false,
            tailscaleApp = p[Keys.tailscaleApp] ?: false,
            listHidden = p[Keys.listHidden] ?: false,
        )
    }

    suspend fun setAppearance(value: Appearance) = data.edit { it[Keys.appearance] = value.name }

    suspend fun setTheme(id: String, dark: Boolean) =
        data.edit { it[if (dark) Keys.darkTheme else Keys.lightTheme] = id }

    suspend fun setFont(id: String) = data.edit { it[Keys.font] = id }

    suspend fun setFontSize(size: Float) = data.edit {
        it[Keys.fontSize] = size.coerceIn(Settings.FONT_SIZES.start, Settings.FONT_SIZES.endInclusive)
    }

    suspend fun setBackgroundAlerts(on: Boolean) = data.edit { it[Keys.backgroundAlerts] = on }

    suspend fun setTailscaleApp(on: Boolean) = data.edit { it[Keys.tailscaleApp] = on }

    suspend fun setListHidden(hidden: Boolean) = data.edit { it[Keys.listHidden] = hidden }
}
