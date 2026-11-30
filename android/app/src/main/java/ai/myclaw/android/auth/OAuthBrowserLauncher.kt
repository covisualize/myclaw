package ai.myclaw.android.auth

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent

/**
 * Opens provider sign-in pages. Prefers a Chrome Custom Tab: it stacks on top of MyClaw's own
 * task, so "Return to MyClaw" / the back button lands straight back in the app. Falls back to
 * the default browser, and reports a real error instead of silently doing nothing.
 */
object OAuthBrowserLauncher {

    fun open(context: Context, url: String): Result<Unit> {
        val uri = Uri.parse(url)
        val customTabsPackage = runCatching {
            CustomTabsClient.getPackageName(context, emptyList(), true)
        }.getOrNull()

        if (customTabsPackage != null) {
            val opened = runCatching {
                val tab = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .setUrlBarHidingEnabled(false)
                    .build()
                tab.intent.setPackage(customTabsPackage)
                if (context !is android.app.Activity) {
                    tab.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                tab.launchUrl(context, uri)
            }
            if (opened.isSuccess) return Result.success(Unit)
        }

        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.recoverCatching { err ->
            if (err is ActivityNotFoundException) {
                throw IllegalStateException("No web browser is installed to open the sign-in page. Install Chrome and try again.")
            }
            throw IllegalStateException("Could not open the sign-in page: ${err.message}")
        }
    }
}
