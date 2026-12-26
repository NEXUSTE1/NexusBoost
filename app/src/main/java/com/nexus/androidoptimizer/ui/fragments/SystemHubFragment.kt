package com.nexus.androidoptimizer.ui.fragments

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nexus.androidoptimizer.R
import com.nexus.androidoptimizer.databinding.FragmentSystemHubBinding
import kotlinx.coroutines.launch

class SystemHubFragment : Fragment() {

    private var _binding: FragmentSystemHubBinding? = null
    private val binding get() = _binding!!
    private var activeSubTag: String = SUB_TWEAKS

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSystemHubBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        activeSubTag = savedInstanceState?.getString(KEY_SUB, SUB_TWEAKS) ?: SUB_TWEAKS
        showSub(activeSubTag)

        binding.subTabTweaks.setOnClickListener { showSub(SUB_TWEAKS) }
        binding.subTabWhitelist.setOnClickListener { showSub(SUB_WHITELIST) }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                com.nexus.androidoptimizer.ui.NexusLocale.langFlow.collect {
                    binding.subTabTweaks.text = com.nexus.androidoptimizer.ui.NexusLocale.t("ปรับแต่ง OS", "OS Tweaks")
                    binding.subTabWhitelist.text = com.nexus.androidoptimizer.ui.NexusLocale.t("แอป & Whitelist", "Apps & Whitelist")
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KEY_SUB, activeSubTag)
        super.onSaveInstanceState(outState)
    }

    private fun showSub(tag: String) {
        val fm = childFragmentManager
        val tx = fm.beginTransaction()
        val existing = fm.findFragmentByTag(tag)
        val current = fm.findFragmentByTag(activeSubTag)
        if (current != null && current !== existing && current.isAdded) {
            tx.hide(current)
        }
        if (existing != null) {
            tx.show(existing)
        } else {
            val created = if (tag == SUB_WHITELIST) AppsCleanerFragment() else TweaksFragment()
            tx.add(R.id.systemSubContainer, created, tag)
        }
        activeSubTag = tag
        tx.commitAllowingStateLoss()

        binding.subTabTweaks.isSelected = tag == SUB_TWEAKS
        binding.subTabWhitelist.isSelected = tag == SUB_WHITELIST
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val KEY_SUB = "sub_tab"
        private const val SUB_TWEAKS = "sub_tweaks"
        private const val SUB_WHITELIST = "sub_whitelist"
    }
}
