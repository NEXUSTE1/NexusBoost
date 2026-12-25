package com.nexus.androidoptimizer.ui.fragments

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.nexus.androidoptimizer.databinding.FragmentAppsCleanerBinding
import com.nexus.androidoptimizer.databinding.ItemManagedAppBinding
import com.nexus.androidoptimizer.system.ManagedAppInfo
import com.nexus.androidoptimizer.ui.OptimizerViewModel
import kotlinx.coroutines.launch

class AppsCleanerFragment : Fragment() {

    private var _binding: FragmentAppsCleanerBinding? = null
    private val binding get() = _binding!!
    private val viewModel: OptimizerViewModel by activityViewModels()

    private var allApps: List<ManagedAppInfo> = emptyList()
    private var currentQuery: String = ""

    private lateinit var adapter: ManagedAppsAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAppsCleanerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = ManagedAppsAdapter { pkg, isProtected ->
            viewModel.toggleAppProtection(pkg, isProtected)
        }
        binding.rvApps.layoutManager = LinearLayoutManager(requireContext())
        binding.rvApps.adapter = adapter
        binding.rvApps.itemAnimator = null // zero flicker on switch toggle

        binding.btnOpenStorage.setOnClickListener {
            openSafeSettingsIntent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS, Settings.ACTION_SETTINGS)
        }
        binding.btnOpenBattery.setOnClickListener {
            openSafeSettingsIntent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, Settings.ACTION_SETTINGS)
        }

        binding.etAppSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                currentQuery = s?.toString()?.trim()?.lowercase() ?: ""
                applyFilter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    allApps = state.managedApps
                    applyFilter()
                }
            }
        }
    }

    private fun applyFilter() {
        val filtered = if (currentQuery.isEmpty()) {
            allApps
        } else {
            allApps.filter {
                it.appName.lowercase().contains(currentQuery) ||
                    it.packageName.lowercase().contains(currentQuery)
            }
        }
        val protectedCount = allApps.count { it.isProtected }
        binding.tvAppsSummary.text = "พบทั้งหมด ${allApps.size} แอป • ปกป้องไว้ $protectedCount แอป (แสดง ${filtered.size})"
        adapter.submitList(filtered)
    }

    private fun openSafeSettingsIntent(primaryAction: String, fallbackAction: String) {
        try {
            startActivity(Intent(primaryAction))
        } catch (_: Throwable) {
            try {
                startActivity(Intent(fallbackAction))
            } catch (_: Throwable) {
                Toast.makeText(requireContext(), "ไม่สามารถเปิดหน้าตั้งค่าบนอุปกรณ์นี้ได้", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}

private class ManagedAppsAdapter(
    private val onToggle: (String, Boolean) -> Unit
) : ListAdapter<ManagedAppInfo, ManagedAppsAdapter.VH>(DIFF) {

    class VH(val binding: ItemManagedAppBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemManagedAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val b = holder.binding
        b.tvAppName.text = item.appName
        b.tvPackageName.text = item.packageName
        b.tvProtectBadge.text = when {
            item.isSystemProtected -> "🔒 ปกป้องอัตโนมัติ (แอปสำคัญของระบบ)"
            item.isUserProtected -> "🛡️ ปกป้องโดยผู้ใช้ (ไม่หยุดการทำงาน)"
            else -> "⚡ จัดการพื้นหลังได้เมื่อกด Smart Boost"
        }

        b.switchProtect.setOnCheckedChangeListener(null)
        b.switchProtect.isChecked = item.isProtected
        b.switchProtect.isEnabled = !item.isSystemProtected
        if (!item.isSystemProtected) {
            b.switchProtect.setOnCheckedChangeListener { _, checked ->
                onToggle(item.packageName, checked)
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<ManagedAppInfo>() {
            override fun areItemsTheSame(oldItem: ManagedAppInfo, newItem: ManagedAppInfo): Boolean =
                oldItem.packageName == newItem.packageName

            override fun areContentsTheSame(oldItem: ManagedAppInfo, newItem: ManagedAppInfo): Boolean =
                oldItem == newItem
        }
    }
}
