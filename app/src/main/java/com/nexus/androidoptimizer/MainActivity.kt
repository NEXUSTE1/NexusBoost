package com.nexus.androidoptimizer

import android.os.Bundle
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nexus.androidoptimizer.databinding.ActivityMainBinding
import com.nexus.androidoptimizer.nexus.NexusNative
import com.nexus.androidoptimizer.system.FramePacingMonitor
import com.nexus.androidoptimizer.ui.OptimizerViewModel
import com.nexus.androidoptimizer.ui.fragments.DashboardFragment
import com.nexus.androidoptimizer.ui.fragments.GameTurboFragment
import com.nexus.androidoptimizer.ui.fragments.NexusEngineFragment
import com.nexus.androidoptimizer.ui.fragments.SystemHubFragment
import kotlinx.coroutines.launch

class MainActivity : FragmentActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: OptimizerViewModel by viewModels()
    private val frameMonitor = FramePacingMonitor()

    private var activeTag: String = TAG_DASHBOARD

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        lifecycle.addObserver(frameMonitor)

        val engineTag = if (NexusNative.isNativeLoaded) "v${BuildConfig.VERSION_NAME} • อัปเดต" else "v${BuildConfig.VERSION_NAME} REF"
        binding.tvNativeBadge.text = engineTag
        binding.tvNativeBadge.setOnClickListener {
            showTab(TAG_ENGINE)
            viewModel.checkForAppUpdate()
        }

        if (savedInstanceState == null) {
            showTab(TAG_DASHBOARD)
        } else {
            activeTag = savedInstanceState.getString(KEY_ACTIVE_TAB, TAG_DASHBOARD)
            updateTabHighlight(activeTag)
        }

        binding.tabDashboard.setOnClickListener { showTab(TAG_DASHBOARD) }
        binding.tabApps.setOnClickListener { showTab(TAG_GAME_OC) }
        binding.tabTweaks.setOnClickListener { showTab(TAG_SYSTEM_HUB) }
        binding.tabEngine.setOnClickListener { showTab(TAG_ENGINE) }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    state.telemetry?.let { t ->
                        val autoStr = if (state.autoBoostEnabled) " • Auto ON" else ""
                        binding.tvHeaderDevice.text = "${t.deviceModel} • ${t.androidVersionLabel}$autoStr"
                    }
                    if (state.updateInfo?.hasUpdate == true) {
                        binding.tvNativeBadge.text = "ใหม่ v${state.updateInfo.latestVersion}!"
                    }
                    viewModel.optimizerEngine.applyWindowPerformanceHints(this@MainActivity, state.selectedMode)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.startTelemetryLoop()
    }

    override fun onResume() {
        super.onResume()
        isInForeground = true
    }

    override fun onPause() {
        isInForeground = false
        super.onPause()
    }

    override fun onStop() {
        isInForeground = false
        viewModel.stopTelemetryLoop()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KEY_ACTIVE_TAB, activeTag)
        super.onSaveInstanceState(outState)
    }

    private fun showTab(tag: String) {
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()

        val existing = fm.findFragmentByTag(tag)
        val current = fm.findFragmentByTag(activeTag)

        if (current != null && current !== existing && current.isAdded) {
            tx.hide(current)
        }

        if (existing != null) {
            tx.show(existing)
        } else {
            val created: Fragment = when (tag) {
                TAG_DASHBOARD -> DashboardFragment()
                TAG_GAME_OC -> GameTurboFragment()
                TAG_SYSTEM_HUB -> SystemHubFragment()
                TAG_ENGINE -> NexusEngineFragment()
                else -> DashboardFragment()
            }
            tx.add(R.id.fragmentContainer, created, tag)
        }

        activeTag = tag
        tx.commitAllowingStateLoss()
        updateTabHighlight(tag)
    }

    private fun updateTabHighlight(tag: String) {
        val activeColor = ContextCompat.getColor(this, R.color.nexus_emerald)
        val inactiveColor = ContextCompat.getColor(this, R.color.nexus_text_muted)

        val tabs = listOf(
            Triple(TAG_DASHBOARD, binding.ivTabDashboard, binding.tvTabDashboard),
            Triple(TAG_GAME_OC, binding.ivTabApps, binding.tvTabApps),
            Triple(TAG_SYSTEM_HUB, binding.ivTabTweaks, binding.tvTabTweaks),
            Triple(TAG_ENGINE, binding.ivTabEngine, binding.tvTabEngine),
        )
        for ((t, iv, tv) in tabs) {
            val c = if (t == tag) activeColor else inactiveColor
            iv.setColorFilter(c)
            tv.setTextColor(c)
        }
    }

    companion object {
        @Volatile
        var isInForeground: Boolean = false
            private set

        private const val KEY_ACTIVE_TAB = "active_tab"
        private const val TAG_DASHBOARD = "tab_dashboard"
        private const val TAG_GAME_OC = "tab_game_oc"
        private const val TAG_SYSTEM_HUB = "tab_system_hub"
        private const val TAG_ENGINE = "tab_engine"
    }
}
