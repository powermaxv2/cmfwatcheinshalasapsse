package tools.fmc.companion.hub

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "CmfHubA11y"

/**
 * Rootless, wireless-ADB-independent hotspot toggle.
 * When the watch asks to start or stop the hotspot, opens Quick Settings (or Tethering Settings)
 * and clicks the Hotspot tile/switch, then closes the shade.
 */
class HubA11yService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Driven on demand by toggleHotspot()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: HubA11yService? = null
            private set

        private val main = Handler(Looper.getMainLooper())
        private val KEYWORDS = listOf(
            "point d'accès", "point d'acces", "point d\u2019accès", "point d\u2019acces",
            "partage de connexion", "hotspot", "modem", "tether", "wi-fi ap", "wifi ap",
        )

        fun isReady(): Boolean = instance != null

        /** Attempts to toggle the hotspot via Quick Settings tile, falling back to Tether Settings. */
        suspend fun toggleHotspot(wantOn: Boolean): Boolean {
            val svc = instance ?: return false
            val done = CompletableDeferred<Boolean>()
            main.post {
                try {
                    svc.performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
                } catch (_: Exception) {
                }
                // Wait for Quick Settings shade to render
                main.postDelayed({
                    val clickedQs = svc.tryClickQuickSettingsTile(wantOn)
                    if (clickedQs) {
                        main.postDelayed({
                            runCatching { svc.performGlobalAction(GLOBAL_ACTION_BACK) }
                            done.complete(true)
                        }, 450)
                    } else {
                        // Close shade and try Tether Settings screen
                        runCatching { svc.performGlobalAction(GLOBAL_ACTION_BACK) }
                        svc.openTetherAndToggle(wantOn, done)
                    }
                }, 650)
            }
            return withTimeoutOrNull(7_000) { done.await() } ?: false
        }
    }

    private fun tryClickQuickSettingsTile(wantOn: Boolean): Boolean {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        runCatching { windows?.forEach { w -> w.root?.let { roots += it } } }
        rootInActiveWindow?.let { roots += it }
        for (r in roots) {
            val tile = findMatchingNode(r) { node ->
                val txt = listOfNotNull(node.text, node.contentDescription, node.stateDescription)
                    .joinToString(" ").lowercase()
                KEYWORDS.any { it in txt } && (node.isClickable || node.parent?.isClickable == true)
            }
            if (tile != null) {
                val target = if (tile.isClickable) tile else tile.parent ?: tile
                val stateStr = listOfNotNull(target.stateDescription, target.contentDescription, tile.stateDescription)
                    .joinToString(" ").lowercase()
                val alreadyOn = target.isChecked || target.isSelected ||
                    ("activé" in stateStr && "désactivé" !in stateStr) ||
                    ("active" in stateStr && "inactive" !in stateStr) ||
                    (Regex("\\bon\\b").containsMatchIn(stateStr) && !Regex("\\boff\\b").containsMatchIn(stateStr))
                // Only click if state differs (or if we can't tell, click anyway since Hotspot.toggle already checked isOn())
                val knownOff = ("désactivé" in stateStr) || ("inactif" in stateStr) || Regex("\\boff\\b").containsMatchIn(stateStr)
                if ((wantOn && !alreadyOn) || (!wantOn && !knownOff) || (!alreadyOn && !knownOff)) {
                    Log.i(TAG, "Clicking QS tile: text=${tile.text} desc=${tile.contentDescription} state=$stateStr")
                    return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                return true
            }
        }
        return false
    }

    private fun openTetherAndToggle(wantOn: Boolean, done: CompletableDeferred<Boolean>) {
        val launched = runCatching {
            startActivity(Intent("android.settings.TETHER_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
        if (!launched) {
            runCatching { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        main.postDelayed({
            val ok = tryClickSettingsSwitch(wantOn)
            if (ok) {
                main.postDelayed({
                    runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
                    done.complete(true)
                }, 500)
            } else {
                // Maybe first screen lists "Point d'accès Wi-Fi" row which opens a sub-page with the switch
                val row = rootInActiveWindow?.let { r ->
                    findMatchingNode(r) { n ->
                        val t = listOfNotNull(n.text, n.contentDescription).joinToString(" ").lowercase()
                        KEYWORDS.any { it in t } && (n.isClickable || n.parent?.isClickable == true)
                    }
                }
                if (row != null) {
                    (if (row.isClickable) row else row.parent)?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    main.postDelayed({
                        val ok2 = tryClickSettingsSwitch(wantOn)
                        main.postDelayed({
                            runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
                            done.complete(ok2)
                        }, 500)
                    }, 700)
                } else {
                    done.complete(false)
                }
            }
        }, 900)
    }

    private fun tryClickSettingsSwitch(wantOn: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val sw = findMatchingNode(root) { n ->
            val cls = n.className?.toString().orEmpty()
            n.isCheckable || "Switch" in cls || "CheckBox" in cls || "ToggleButton" in cls
        } ?: return false
        if (sw.isChecked == wantOn) return true
        val target = if (sw.isClickable) sw else sw.parent ?: sw
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun findMatchingNode(root: AccessibilityNodeInfo, pred: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var visited = 0
        while (q.isNotEmpty() && visited < 250) {
            val n = q.removeFirst()
            visited++
            if (pred(n)) return n
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { q.add(it) }
            }
        }
        return null
    }
}
