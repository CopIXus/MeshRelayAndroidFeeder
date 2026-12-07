package us.copix.meshrelay.feeder.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import us.copix.meshrelay.feeder.BuildConfig
import us.copix.meshrelay.feeder.R
import us.copix.meshrelay.feeder.databinding.ActivityAboutBinding
import us.copix.meshrelay.feeder.update.GitHubUpdateChecker
import us.copix.meshrelay.feeder.update.UpdateCheckResult
import us.copix.meshrelay.feeder.update.UpdateCoordinator

class AboutActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAboutBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAboutBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.aboutVersion.text = "v${BuildConfig.VERSION_NAME}"
        binding.aboutUpdateStatus.text = getString(R.string.update_checking_body)
        binding.aboutBack.setOnClickListener { finish() }
        binding.linkThisProject.setOnClickListener {
            openUrl(getString(R.string.github_this_project_url))
        }
        binding.linkMeshRelayServer.setOnClickListener {
            openUrl(getString(R.string.github_meshrelay_server_url))
        }
        binding.aboutCheckUpdates.setOnClickListener {
            UpdateCoordinator.checkNow(this)
        }

        refreshUpdateStatus()
    }

    private fun refreshUpdateStatus() {
        lifecycleScope.launch {
            when (val result = GitHubUpdateChecker.check()) {
                is UpdateCheckResult.UpToDate -> {
                    binding.aboutUpdateStatus.text =
                        getString(R.string.update_up_to_date, result.current)
                }
                is UpdateCheckResult.UpdateAvailable -> {
                    binding.aboutUpdateStatus.text =
                        getString(R.string.update_available_title, result.update.versionName)
                }
                is UpdateCheckResult.Failed -> {
                    binding.aboutUpdateStatus.text = result.message
                }
            }
        }
    }

    private fun openUrl(url: String) {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }
}
