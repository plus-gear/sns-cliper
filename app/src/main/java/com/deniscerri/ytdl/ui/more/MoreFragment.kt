package com.deniscerri.ytdl.ui.more

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.NavHostFragment
import com.deniscerri.ytdl.R

/**
 * The settings tab: the settings list itself, unfolded here instead of behind
 * a separate menu entry and screen.
 */
class MoreFragment : Fragment() {
    private var settingsHost: NavHostFragment? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_more, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val host = (childFragmentManager.findFragmentById(R.id.more_container) as? NavHostFragment)
            ?: NavHostFragment.create(R.navigation.settings_nav).also {
                childFragmentManager.beginTransaction()
                    .replace(R.id.more_container, it)
                    .setPrimaryNavigationFragment(it)
                    .commitNow()
            }
        settingsHost = host

        // back steps out of a settings sub-page before it can close the app
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val controller = settingsHost?.navController
                if (controller != null && controller.previousBackStackEntry != null) {
                    controller.popBackStack()
                } else {
                    isEnabled = false
                    requireActivity().onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
    }
}
