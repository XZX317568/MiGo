package me.hyperpods.bridge.ui

import android.content.Intent
import android.net.Uri
import androidx.fragment.app.FragmentActivity
import me.hyperpods.bridge.R

internal class AboutActions(
    private val activity: FragmentActivity,
    private val links: ProjectLinks.Links? = ProjectLinks.official,
) {
    private fun showInfo(title: Int, message: CharSequence) {
        if (activity.isFinishing || activity.isDestroyed) return
        showFloatingInfoSheet(activity, title, message, buttonRes = R.string.update_close)
    }

    internal fun open(url: String) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: RuntimeException) {
            showInfo(R.string.about_browser_error, url)
        }
    }

    fun repository() {
        if (links == null) showInfo(R.string.about_github, activity.getString(R.string.about_github_pending))
        else open(links.home)
    }

    fun updates() {
        if (links == null) showInfo(R.string.about_updates, activity.getString(R.string.about_github_pending))
        else UpdateSheet.open(activity, links)
    }

    fun support() {
        SupportSheet.open(activity, links)
    }
}
