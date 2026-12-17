package de.uditkaro.rax.ui.browser

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.core.content.edit
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Keeps the pages of each host apart: their cookies, storage, cache and service workers, so one computer's
 * `localhost` does not get what another computer's `localhost` stored. A WebView that has profiles keeps a profile
 * for each host. With an older one, the app has one set of data, and it is cleared when the browser opens for
 * another host than the one before. Its functions are for the main thread.
 */
internal object BrowserData {
    private const val PROFILE_PREFIX = "host-"
    private const val PREFERENCES = "browser"
    private const val LAST_HOST = "last_host"

    /** Whether the installed WebView keeps a profile for each host. */
    private val separate: Boolean get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    private fun profileName(hostId: String): String = PROFILE_PREFIX + hostId

    /** Gives [web] the profile of [hostId]. Call it before the WebView does anything else. */
    fun useProfile(web: WebView, hostId: String) {
        if (!separate) return
        val name = profileName(hostId)
        ProfileStore.getInstance().getOrCreateProfile(name)
        WebViewCompat.setProfile(web, name)
    }

    /** The cookies of the pages of [hostId], which any thread may then read. Call it on the main thread. */
    fun cookieManager(hostId: String): CookieManager =
        if (separate) ProfileStore.getInstance().getOrCreateProfile(profileName(hostId)).cookieManager else CookieManager.getInstance()

    /**
     * Without profiles, clears the cookies and storage that another host's pages left, before the browser opens
     * for [hostId]. Returns true when the WebView must also clear its cache before it loads a page.
     */
    suspend fun clearForHost(context: Context, hostId: String): Boolean {
        if (separate) return false
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        if (preferences.getString(LAST_HOST, null) == hostId) return false
        suspendCancellableCoroutine { done -> CookieManager.getInstance().removeAllCookies { done.resume(Unit) } }
        // The storage pages keep other than cookies, such as local storage, IndexedDB and service workers.
        WebStorage.getInstance().deleteAllData()
        preferences.edit { putString(LAST_HOST, hostId) }
        return true
    }

    /** Deletes the profiles of the hosts that are not in [hostIds], the hosts Rax has. */
    fun forgetOtherHosts(hostIds: Set<String>) {
        if (!separate) return
        val store = ProfileStore.getInstance()
        val keep = hostIds.map(::profileName).toSet()
        for (name in store.allProfileNames) {
            if (!name.startsWith(PROFILE_PREFIX) || name in keep) continue
            try {
                store.deleteProfile(name)
            } catch (_: IllegalStateException) {
                // An open WebView uses it, and the next host removal tries again.
            }
        }
    }
}
