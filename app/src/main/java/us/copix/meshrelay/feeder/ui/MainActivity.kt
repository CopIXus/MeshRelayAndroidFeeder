package us.copix.meshrelay.feeder.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Menu
import android.view.MenuItem
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import us.copix.meshrelay.feeder.R
import us.copix.meshrelay.feeder.databinding.ActivityMainBinding
import us.copix.meshrelay.feeder.service.FeederService
import us.copix.meshrelay.feeder.update.UpdateCoordinator
import us.copix.meshrelay.feeder.usb.UsbInventory

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val usb by lazy { UsbInventory(this) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        FeederService.start(this)
        usb.requestAll()
        maybeRequestBatteryExemption()

        binding.consoleWeb.settings.javaScriptEnabled = true
        binding.consoleWeb.settings.domStorageEnabled = true
        binding.consoleWeb.webChromeClient = WebChromeClient()
        binding.consoleWeb.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (url.startsWith("http://127.0.0.1:8820") ||
                    url.startsWith("http://localhost:8820") ||
                    url.startsWith("http://127.0.0.1:8820/") ||
                    url.startsWith("http://localhost:8820/")
                ) {
                    return false
                }
                if (url.startsWith("http")) {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    return true
                }
                return false
            }
        }
        binding.bootHint.visibility = android.view.View.VISIBLE
        binding.consoleWeb.postDelayed({
            binding.bootHint.visibility = android.view.View.GONE
            binding.consoleWeb.loadUrl("http://127.0.0.1:8820/")
            UpdateCoordinator.maybeAutoCheck(this)
        }, 800)
    }

    override fun onResume() {
        super.onResume()
        usb.requestAll()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "About")
        menu.add(0, 2, 1, "Reload")
        menu.add(0, 3, 2, getString(R.string.menu_check_updates))
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            1 -> {
                startActivity(Intent(this, AboutActivity::class.java))
                true
            }
            2 -> {
                binding.consoleWeb.reload()
                true
            }
            3 -> {
                UpdateCoordinator.checkNow(this)
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            usb.requestAll()
            Toast.makeText(this, "USB device attached", Toast.LENGTH_SHORT).show()
        }
    }

    private fun maybeRequestBatteryExemption() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(i)
            } catch (_: Exception) {
            }
        }
    }
}
