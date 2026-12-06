package dev.yazin.keyboard.update

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dev.yazin.keyboard.R
import dev.yazin.keyboard.engine.update.ReleaseVersion
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL

/**
 * Looks for a newer version in GitHub's rolling release "latest" whenever one of the app's own screens comes to the
 * foreground (the main screen SetupActivity, and SettingsActivity, which the keyboard's gear opens), and says so there
 * with a dialog that only its buttons close: open the download page, or skip that version for good. Never anywhere
 * else (not over other apps, not over the keyboard). Problems are only logged.
 */
object UpdateCheck {
    /** From `git remote get-url origin`: the owner's fork, whose CI publishes the APK. */
    private const val REPOSITORY = "TalipV/audio-keyboard"
    private const val RELEASE_API_URL = "https://api.github.com/repos/$REPOSITORY/releases/tags/latest"
    private const val RELEASE_PAGE_URL = "https://github.com/$REPOSITORY/releases/tag/latest"

    /** GitHub allows 60 unauthenticated requests per hour and IP. */
    private const val MIN_INTERVAL_MS = 5 * 60_000L
    private const val TIMEOUT_MS = 15_000

    /** Its own file, so a settings backup never carries a found or skipped version to another phone. */
    private const val STORE = "update_check"
    private const val FOUND = "found_version"
    private const val SKIPPED = "skipped_version"
    private const val TAG = "KbdUpdate"

    private val main = Handler(Looper.getMainLooper())
    /** SystemClock.elapsedRealtime() of the last request: changing the clock doesn't matter. Main thread. */
    private var lastCheckAt: Long? = null
    /** The main screen while it is in the foreground. Main thread. */
    private var screen: WeakReference<Activity>? = null
    private var dialog: AlertDialog? = null

    /** The main screen came to the foreground (onResume). Main thread. */
    fun onMainScreenShown(activity: Activity) {
        screen = WeakReference(activity)
        // A version found earlier, even in an earlier run, is shown at once.
        showIfNewer(activity)
        val now = SystemClock.elapsedRealtime()
        lastCheckAt?.let { if (now - it < MIN_INTERVAL_MS) return }
        lastCheckAt = now
        val app = activity.applicationContext
        Thread({
            val found = try {
                releasedVersion()
            } catch (e: Exception) {
                Log.w(TAG, "update check failed: ${e.javaClass.simpleName}") // offline, timeout, odd reply
                null
            } ?: return@Thread
            store(app).edit().putString(FOUND, found).apply()
            main.post { screen?.get()?.let { showIfNewer(it) } }
        }, "update-check").start()
    }

    /**
     * The main screen left the foreground (onPause): its dialog goes with it and comes back on its return, so a visit to
     * the download page leaves it waiting, and a rotation leaks no window.
     */
    fun onMainScreenHidden(activity: Activity) {
        if (screen?.get() === activity) screen = null
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        dialog = null
    }

    /** The version the release offers, or null (not 200, no assets, no version in the title): only logged. */
    private fun releasedVersion(): String? {
        val c = URL(RELEASE_API_URL).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", "audio-keyboard-update-check")
            if (c.responseCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "update check: GitHub answered ${c.responseCode}")
                return null
            }
            val body = c.inputStream.bufferedReader().use { it.readText() }
            return ReleaseVersion.offered(body).also { if (it == null) Log.i(TAG, "update check: no assets or no version in the title") }
        } finally {
            c.disconnect()
        }
    }

    private fun showIfNewer(activity: Activity) {
        if (dialog != null || screen?.get() !== activity || activity.isFinishing || activity.isDestroyed) return
        val prefs = store(activity)
        val found = prefs.getString(FOUND, "").orEmpty()
        val installed = runCatching { activity.packageManager.getPackageInfo(activity.packageName, 0).versionName }.getOrNull().orEmpty()
        if (!ReleaseVersion.isNewer(found, installed) || found == prefs.getString(SKIPPED, "")) return
        // The activity's DeviceDefault DayNight theme: light or dark as the system is.
        val d = AlertDialog.Builder(activity)
            .setTitle(R.string.update_title)
            .setMessage(activity.getString(R.string.update_message, installed, found))
            .setCancelable(false)
            .setPositiveButton(R.string.update_open_download_page, null) // set below: it must not close the dialog
            .setNegativeButton(R.string.update_skip_version) { _, _ -> prefs.edit().putString(SKIPPED, found).apply() }
            .create()
        d.setCanceledOnTouchOutside(false)
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASE_PAGE_URL)))
                } catch (e: Exception) {
                    Log.w(TAG, "update check: no app opens the download page (${e.javaClass.simpleName})")
                }
            }
        }
        d.setOnDismissListener { if (dialog === d) dialog = null }
        dialog = d
        d.show()
    }

    private fun store(context: Context) = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
}
