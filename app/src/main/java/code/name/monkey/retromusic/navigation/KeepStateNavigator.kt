package code.name.monkey.retromusic.navigation

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination
import androidx.navigation.NavGraph
import androidx.navigation.NavOptions
import androidx.navigation.Navigator
import androidx.navigation.fragment.FragmentNavigator
import code.name.monkey.retromusic.R

/**
 * Same job as FragmentNavigator, but pages are hidden instead of replaced, so their views stay
 * alive and going back does not rebuild anything.
 *
 * - Bottom bar pages ([tabIds]) are created once and are never removed.
 * - Any other page stays loaded as long as it is in the back stack, and is removed when popped.
 */
@Navigator.Name("fragment")
class KeepStateNavigator(
    private val context: Context,
    private val fragmentManager: FragmentManager,
    private val containerId: Int
) : Navigator<FragmentNavigator.Destination>() {

    /** Set before the graph is assigned to the NavController. */
    var tabIds: Set<Int> = emptySet()

    // Holds fragments added by transactions that have not run yet, too.
    private val fragments = HashMap<String, Fragment>()
    private val popAnims = HashMap<String, IntArray>()
    private val pendingRemovals = LinkedHashSet<String>()
    private var pendingPopAnim: IntArray? = null
    private val handler = Handler(Looper.getMainLooper())
    private val applyPop = Runnable {
        val top = state.backStack.value.lastOrNull() ?: return@Runnable
        val anim = pendingPopAnim ?: defaultPopAnim
        show(top, anim[0], anim[1])
    }

    private val defaultPopAnim
        get() = intArrayOf(R.anim.retro_fragment_close_enter, R.anim.retro_fragment_close_exit)

    override fun createDestination() = FragmentNavigator.Destination(this)

    override fun navigate(
        entries: List<NavBackStackEntry>,
        navOptions: NavOptions?,
        navigatorExtras: Extras?
    ) {
        if (fragmentManager.isStateSaved) return
        for (entry in entries) {
            val first = state.backStack.value.isEmpty()
            val tag = tagFor(entry)
            popAnims[tag] = intArrayOf(
                navOptions.anim({ popEnterAnim }, R.anim.retro_fragment_close_enter),
                navOptions.anim({ popExitAnim }, R.anim.retro_fragment_close_exit)
            )
            state.push(entry)
            if (entry.destination.id in tabIds) {
                // Switching bottom bar pages: the same quick fade in, whatever the bar's own
                // options say. It is a property animation that always ends fully visible (a view
                // animation left a hidden page see-through).
                show(entry, 0, 0, fadeIn = !first)
            } else {
                show(
                    entry,
                    if (first) 0 else navOptions.anim({ enterAnim }, R.anim.retro_fragment_open_enter),
                    if (first) 0 else navOptions.anim({ exitAnim }, R.anim.retro_fragment_open_exit)
                )
            }
        }
    }

    // Reached by launchSingleTop: same back stack entry, possibly with new arguments.
    override fun navigate(
        destination: FragmentNavigator.Destination,
        args: Bundle?,
        navOptions: NavOptions?,
        navigatorExtras: Extras?
    ): NavDestination? {
        if (fragmentManager.isStateSaved) return null
        val top = state.backStack.value.lastOrNull() ?: return null
        if (destination.id in tabIds) return destination
        val tag = tagFor(top)
        val old = find(tag) ?: return destination
        if (sameArgs(old.arguments, args)) return destination
        val new = create(destination, args)
        fragments[tag] = new
        fragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .remove(old)
            .add(containerId, new, tag)
            .setPrimaryNavigationFragment(new)
            .commit()
        return destination
    }

    override fun popBackStack(popUpTo: NavBackStackEntry, savedState: Boolean) {
        if (fragmentManager.isStateSaved) return
        val tag = tagFor(popUpTo)
        if (pendingPopAnim == null) pendingPopAnim = popAnims[tag]
        // savedState = switching bottom bar tabs: those pages are restored later, keep them.
        if (!savedState && popUpTo.destination.id !in tabIds) {
            pendingRemovals.add(tag)
            popAnims.remove(tag)
        }
        state.pop(popUpTo, savedState)
        // NavController pops one entry at a time and may navigate right after, so apply
        // everything together in a single transaction.
        handler.removeCallbacks(applyPop)
        handler.post(applyPop)
    }

    /** Creates the bottom bar pages that don't exist yet, hidden. */
    fun preloadTabs(graph: NavGraph) {
        val transaction = fragmentManager.beginTransaction().setReorderingAllowed(true)
        for (id in tabIds) {
            val tag = tabTag(id)
            if (find(tag) != null) continue
            val destination = graph.findNode(id) as? FragmentNavigator.Destination ?: continue
            val fragment = create(destination, null)
            fragments[tag] = fragment
            transaction.add(containerId, fragment, tag)
                .hide(fragment)
                .setMaxLifecycle(fragment, Lifecycle.State.STARTED)
        }
        transaction.commit()
    }

    private fun show(entry: NavBackStackEntry, enter: Int, exit: Int, fadeIn: Boolean = false) {
        handler.removeCallbacks(applyPop)
        pendingPopAnim = null
        if (fragmentManager.isStateSaved) return

        val tag = tagFor(entry)
        val existing = find(tag)
        val target = existing
            ?: create(entry.destination as FragmentNavigator.Destination, entry.arguments)

        val transaction = fragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .setCustomAnimations(enter, exit)

        // Popped pages, and the oldest kept ones beyond [MAX_KEPT_PAGES]
        val removing = HashSet<String>(pendingRemovals)
        removing += evictedTags(entry)
        for (removed in removing) {
            find(removed)?.let {
                // Its own transitions would run on top of the page's own back animation
                it.clearTransitions()
                transaction.remove(it)
            }
            fragments.remove(removed)
        }
        pendingRemovals.clear()

        val others = (fragmentManager.fragments.filter { it.id == containerId } + fragments.values)
            .distinct()
            .filter { it !== target && it.tag !in removing }
        for (other in others) {
            if (find(other.tag ?: continue) !== other) continue
            other.clearTransitions()
            other.view?.resetLook()
            transaction.hide(other).setMaxLifecycle(other, Lifecycle.State.STARTED)
        }

        if (existing == null) {
            fragments[tag] = target
            transaction.add(containerId, target, tag)
        } else {
            // Transitions set the first time would replay on a kept view and can leave it faded.
            target.clearTransitions()
            // An animation that ended earlier must not keep holding the kept view see-through.
            target.view?.resetLook()
            transaction.show(target)
            transaction.runOnCommit {
                target.view?.let { ViewCompat.requestApplyInsets(it) }
            }
        }
        if (fadeIn) {
            transaction.runOnCommit { target.view?.fadeIn() }
        }
        transaction.setMaxLifecycle(target, Lifecycle.State.RESUMED)
            .setPrimaryNavigationFragment(target)
            .commit()
    }

    /** Back to a plain, fully visible view: no running animation, none left holding it. */
    private fun View.resetLook() {
        animate().cancel()
        clearAnimation()
        alpha = 1f
        scaleX = 1f
        scaleY = 1f
    }

    /** The bottom bar page coming in: fades in while settling from a little smaller. */
    private fun View.fadeIn() {
        resetLook()
        alpha = 0f
        scaleX = 0.94f
        scaleY = 0.94f
        animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(210)
            .setInterpolator(DecelerateInterpolator())
            .withLayer()
            .withEndAction { alpha = 1f; scaleX = 1f; scaleY = 1f }
            .start()
    }

    /**
     * Pages that are not on the bottom bar keep their views only up to [MAX_KEPT_PAGES] (the
     * newest ones), to spare memory. An older one is removed here but its back stack entry stays:
     * going back to it builds it again. Pages left from other tabs' saved stacks count as oldest.
     */
    private fun evictedTags(current: NavBackStackEntry): List<String> {
        val stacked = state.backStack.value
            .filter { it.destination.id !in tabIds }
            .map { it.id }
        val loaded = (fragmentManager.fragments.filter { it.id == containerId }.mapNotNull { it.tag } +
            fragments.keys)
            .distinct()
            .filter { !it.startsWith(TAB_PREFIX) && it !in pendingRemovals }
        val ordered = loaded.filter { it !in stacked } +
            stacked.filter { it in loaded || it == current.id }
        return ordered.dropLast(MAX_KEPT_PAGES)
    }

    private fun find(tag: String): Fragment? =
        fragments[tag] ?: fragmentManager.findFragmentByTag(tag)?.also { fragments[tag] = it }

    private fun create(destination: FragmentNavigator.Destination, args: Bundle?): Fragment {
        var className = destination.className
        if (className[0] == '.') className = context.packageName + className
        return fragmentManager.fragmentFactory.instantiate(context.classLoader, className)
            .apply { arguments = args }
    }

    private fun tagFor(entry: NavBackStackEntry) =
        if (entry.destination.id in tabIds) tabTag(entry.destination.id) else entry.id

    private fun tabTag(id: Int) = "$TAB_PREFIX$id"

    @Suppress("DEPRECATION")
    private fun sameArgs(a: Bundle?, b: Bundle?): Boolean {
        val keys = a?.keySet().orEmpty()
        return keys == b?.keySet().orEmpty() && keys.all { a?.get(it) == b?.get(it) }
    }

    private fun NavOptions?.anim(pick: NavOptions.() -> Int, fallback: Int): Int =
        this?.pick()?.takeIf { it != -1 } ?: fallback

    private fun Fragment.clearTransitions() {
        enterTransition = null
        exitTransition = null
        reenterTransition = null
        returnTransition = null
    }

    override fun onSaveState(): Bundle = Bundle().apply {
        popAnims.forEach { (tag, anim) -> putIntArray(tag, anim) }
    }

    override fun onRestoreState(savedState: Bundle) {
        savedState.keySet().forEach { tag ->
            savedState.getIntArray(tag)?.let { popAnims[tag] = it }
        }
    }

    private companion object {
        const val TAB_PREFIX = "tab:"

        /** Most pages, besides the bottom bar ones, that stay loaded on top of each other. */
        const val MAX_KEPT_PAGES = 4
    }
}
