package us.copix.meshrelay.feeder.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import us.copix.meshrelay.feeder.BuildConfig
import us.copix.meshrelay.feeder.R
import us.copix.meshrelay.feeder.databinding.ActivityAboutBinding

class AboutActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivityAboutBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.aboutVersion.text = "v${BuildConfig.VERSION_NAME}"
        binding.aboutBack.setOnClickListener { finish() }
        binding.linkThisProject.setOnClickListener {
            openUrl(getString(R.string.github_this_project_url))
        }
        binding.linkMeshRelayServer.setOnClickListener {
            openUrl(getString(R.string.github_meshrelay_server_url))
        }
    }

    private fun openUrl(url: String) {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }
}
