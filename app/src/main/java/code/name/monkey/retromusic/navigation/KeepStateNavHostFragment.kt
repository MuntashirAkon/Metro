package code.name.monkey.retromusic.navigation

import androidx.navigation.Navigator
import androidx.navigation.fragment.FragmentNavigator
import androidx.navigation.fragment.NavHostFragment

/** NavHostFragment whose pages are kept alive, see [KeepStateNavigator]. */
class KeepStateNavHostFragment : NavHostFragment() {

    @Deprecated("Deprecated in Java")
    override fun createFragmentNavigator(): Navigator<out FragmentNavigator.Destination> =
        KeepStateNavigator(requireContext(), childFragmentManager, id)
}
