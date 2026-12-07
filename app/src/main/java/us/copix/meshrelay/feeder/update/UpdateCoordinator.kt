package us.copix.meshrelay.feeder.update

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.view.LayoutInflater
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.copix.meshrelay.feeder.R

object UpdateCoordinator {
    private const val PREFS = "updates"
    private const val KEY_LAST_PROMPT_TAG = "last_prompt_tag"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_LAST_NOTIFY_TAG = "last_notify_tag"
    const val AUTO_CHECK_INTERVAL_MS = 15L * 60L * 1000L

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun maybeAutoCheck(activity: Activity) {
        if (activity !is LifecycleOwner) return
        val p = prefs(activity)
        val now = System.currentTimeMillis()
        if (now - p.getLong(KEY_LAST_CHECK_MS, 0L) < AUTO_CHECK_INTERVAL_MS) return

        activity.lifecycleScope.launch {
            when (val result = GitHubUpdateChecker.check()) {
                is UpdateCheckResult.UpdateAvailable -> {
                    p.edit().putLong(KEY_LAST_CHECK_MS, now).apply()
                    val already = p.getString(KEY_LAST_PROMPT_TAG, null)
                    if (already == result.update.tag) {
                        UpdateNotifier.showAvailable(activity, result.update)
                        return@launch
                    }
                    p.edit().putString(KEY_LAST_PROMPT_TAG, result.update.tag).apply()
                    showUpdateDialog(activity, result.update)
                }
                is UpdateCheckResult.UpToDate -> {
                    p.edit().putLong(KEY_LAST_CHECK_MS, now).apply()
                }
                is UpdateCheckResult.Failed -> {
                    // Silent on auto-check; About can show the error.
                }
            }
        }
    }

    /** Background check from the feeder service — posts a notification when an update exists. */
    suspend fun checkInBackground(context: Context): UpdateCheckResult {
        val result = GitHubUpdateChecker.check()
        val p = prefs(context)
        p.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()
        if (result is UpdateCheckResult.UpdateAvailable) {
            val notified = p.getString(KEY_LAST_NOTIFY_TAG, null)
            if (notified != result.update.tag) {
                p.edit().putString(KEY_LAST_NOTIFY_TAG, result.update.tag).apply()
                UpdateNotifier.showAvailable(context, result.update)
            }
        }
        return result
    }

    fun checkNow(activity: Activity, showUpToDateToast: Boolean = true) {
        if (activity !is LifecycleOwner) return
        val progress = AlertDialog.Builder(activity)
            .setTitle(R.string.update_checking_title)
            .setMessage(R.string.update_checking_body)
            .setCancelable(false)
            .create()
        progress.show()

        activity.lifecycleScope.launch {
            val result = GitHubUpdateChecker.check()
            progress.dismiss()
            prefs(activity).edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()
            when (result) {
                is UpdateCheckResult.UpdateAvailable -> {
                    prefs(activity).edit().putString(KEY_LAST_PROMPT_TAG, result.update.tag).apply()
                    showUpdateDialog(activity, result.update)
                }
                is UpdateCheckResult.UpToDate -> {
                    if (showUpToDateToast) {
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.update_up_to_date, result.current),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
                is UpdateCheckResult.Failed -> {
                    Toast.makeText(activity, result.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun showUpdateDialog(activity: Activity, update: AvailableUpdate) {
        if (activity.isFinishing) return
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_available_title, update.versionName))
            .setMessage(
                activity.getString(
                    R.string.update_available_body,
                    update.title,
                    update.versionName,
                )
            )
            .setPositiveButton(R.string.update_install) { _, _ ->
                downloadAndInstall(activity, update)
            }
            .setNegativeButton(R.string.update_later, null)
            .setNeutralButton(R.string.update_release_notes) { _, _ ->
                activity.startActivity(
                    android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse(update.releaseUrl),
                    )
                )
            }
            .show()
    }

    fun downloadAndInstall(activity: Activity, update: AvailableUpdate) {
        if (activity !is LifecycleOwner) return

        if (!ApkInstaller.canRequestInstall(activity)) {
            AlertDialog.Builder(activity)
                .setTitle(R.string.update_permission_title)
                .setMessage(R.string.update_permission_body)
                .setPositiveButton(R.string.update_permission_allow) { _, _ ->
                    ApkInstaller.openUnknownSourcesSettings(activity)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }

        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_update_progress, null)
        val bar = view.findViewById<ProgressBar>(R.id.updateProgress)
        val label = view.findViewById<TextView>(R.id.updateProgressLabel)
        bar.isIndeterminate = true
        label.setText(R.string.update_downloading)

        val dialog = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_downloading_title, update.versionName))
            .setView(view)
            .setCancelable(false)
            .create()
        dialog.show()

        activity.lifecycleScope.launch {
            try {
                val file = GitHubUpdateChecker.downloadApk(activity, update) { downloaded, total ->
                    activity.runOnUiThread {
                        if (total > 0) {
                            bar.isIndeterminate = false
                            bar.max = 100
                            bar.progress = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                            val mb = downloaded / (1024.0 * 1024.0)
                            val totalMb = total / (1024.0 * 1024.0)
                            label.text = activity.getString(
                                R.string.update_download_progress,
                                mb,
                                totalMb,
                            )
                        }
                    }
                }
                dialog.dismiss()
                withContext(Dispatchers.Main) {
                    Toast.makeText(activity, R.string.update_installing, Toast.LENGTH_SHORT).show()
                    ApkInstaller.install(activity, file)
                }
            } catch (e: Exception) {
                dialog.dismiss()
                Toast.makeText(
                    activity,
                    e.message ?: activity.getString(R.string.update_download_failed),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
}
