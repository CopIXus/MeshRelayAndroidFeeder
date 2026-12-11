package us.copix.meshrelay.feeder.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import us.copix.meshrelay.feeder.FeederLog
import us.copix.meshrelay.feeder.R
import us.copix.meshrelay.feeder.databinding.ActivityMainBinding
import us.copix.meshrelay.feeder.service.FeederService
import us.copix.meshrelay.feeder.update.UpdateCoordinator
import us.copix.meshrelay.feeder.update.UpdateNotifier
import us.copix.meshrelay.feeder.usb.UsbInventory

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val usb by lazy { UsbInventory(this) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            binding = ActivityMainBinding.inflate(layoutInflater)
            setContentView(binding.root)
        } catch (e: Exception) {
            Log.e(TAG, "inflate failed", e)
            finish()
            return
        }

        // Keep chrome clear of the system notification bar; WebView content stays below it.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        binding.root.requestApplyInsets()

        try {
            FeederService.start(this)
        } catch (e: Exception) {
            Log.e(TAG, "service start failed", e)
        }

        binding.consoleWeb.settings.javaScriptEnabled = true
        binding.consoleWeb.settings.domStorageEnabled = true
        binding.consoleWeb.addJavascriptInterface(ConsoleBridge(), "FeederApp")
        binding.consoleWeb.webChromeClient = WebChromeClient()
        binding.consoleWeb.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (url.startsWith("http://127.0.0.1:8820") || url.startsWith("http://localhost:8820")) {
                    return false
                }
                if (url.startsWith("http")) {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    return true
                }
                return false
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                FeederLog.record(
                    "error",
                    "console",
                    "Console page crashed",
                    "The USB prompt interrupted the page. It will reload. If a stick stays blocked, unplug it and plug it back in once.",
                )
                view?.post {
                    try {
                        view.loadUrl("http://127.0.0.1:8820/")
                    } catch (e: Exception) {
                        Log.e(TAG, "webview reload failed", e)
                    }
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (intent?.getBooleanExtra(UpdateNotifier.EXTRA_OPEN_UPDATES, false) == true) {
                    intent?.removeExtra(UpdateNotifier.EXTRA_OPEN_UPDATES)
                    view?.evaluateJavascript(
                        "window.setView && window.setView('about'); location.hash='about';",
                        null,
                    )
                    UpdateCoordinator.checkNow(this@MainActivity)
                }
            }
        }
        binding.bootHint.visibility = android.view.View.VISIBLE
        binding.consoleWeb.postDelayed({
            try {
                binding.bootHint.visibility = android.view.View.GONE
                binding.consoleWeb.loadUrl("http://127.0.0.1:8820/")
            } catch (e: Exception) {
                Log.e(TAG, "webview load failed", e)
            }
            // Defer non-critical work so a USB/update failure cannot kill first paint.
            binding.consoleWeb.postDelayed({
                try {
                    usb.requestAll()
                } catch (_: Exception) {
                }
                try {
                    maybeRequestBatteryExemption()
                } catch (_: Exception) {
                }
                try {
                    UpdateCoordinator.maybeAutoCheck(this)
                } catch (_: Exception) {
                }
            }, 1500)
        }, 800)
    }

    override fun onResume() {
        super.onResume()
    }

    inner class ConsoleBridge {
        @JavascriptInterface
        fun checkUpdates() {
            runOnUiThread { UpdateCoordinator.checkNow(this@MainActivity) }
        }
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
                // Same in-console About tab as Live/Setup — no separate back-stack page.
                binding.consoleWeb.evaluateJavascript(
                    "window.setView && window.setView('about'); location.hash='about';",
                    null,
                )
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
            try {
                usb.requestAll()
                Toast.makeText(this, "USB device attached", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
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

    companion object {
        private const val TAG = "MainActivity"
    }
}
