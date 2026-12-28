package com.onebitmonochrome.blacksbbox.app

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.app.BActivityThread

object WelcomeFlowAutomation {
    private const val TAG = "WelcomeFlowAutomation"
    private const val PREFS_NAME = "WelcomeFlowAutomationPrefs"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val processSessions = mutableMapOf<String, Long>()
    private val mainScreenReached = mutableSetOf<String>()
    private val replayedStepIndices = mutableMapOf<String, MutableSet<Int>>()

    @Suppress("DEPRECATION")
    private fun prefs() = BlackBoxCore.getContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS)

    private fun keyPrefix(userId: Int, packageName: String) = "${userId}_${packageName}"

    fun markPendingReplay(userId: Int, packageName: String) {
        val prefix = keyPrefix(userId, packageName)
        prefs().edit()
            .putBoolean("pending_replay_$prefix", true)
            .putLong("pending_replay_ts_$prefix", System.currentTimeMillis())
            .apply()
    }

    fun onActivityResumed(activity: Activity) {
        val packageName = try {
            BActivityThread.getAppPackageName()
        } catch (e: Throwable) {
            null
        } ?: return
        if (packageName == BlackBoxCore.getHostPkg()) return

        val userId = try {
            BActivityThread.getUserId()
        } catch (e: Throwable) {
            0
        }

        val prefix = keyPrefix(userId, packageName)
        val now = System.currentTimeMillis()
        val p = prefs()

        val isNewProcessSession = !processSessions.containsKey(prefix)
        if (isNewProcessSession) {
            processSessions[prefix] = now
            replayedStepIndices.remove(prefix)
            mainScreenReached.remove(prefix)
        }

        if (mainScreenReached.contains(prefix)) {
            restoreVisibility(activity)
            return
        }

        if (isMainContentActivity(activity)) {
            restoreVisibility(activity)
            markMainScreenReached(prefix)
            return
        }

        val hasOpenedBefore = p.getBoolean("has_opened_once_$prefix", false)
        if (isNewProcessSession && !hasOpenedBefore) {
            p.edit().putBoolean("has_opened_once_$prefix", true).apply()
        }

        val isPendingReplay = p.getBoolean("pending_replay_$prefix", false) &&
                (now - p.getLong("pending_replay_ts_$prefix", 0L) < 10 * 60_000L)

        if (hasOpenedBefore && isPrimaryInformationalSplash(activity)) {
            hidePrimarySplashVisually(activity)
        } else {
            restoreVisibility(activity)
        }

        if (isPendingReplay) {
            scheduleReplay(activity, prefix, 0)
        } else {
            attachInteractionRecorder(activity, prefix)
        }
    }

    private fun isPrimaryInformationalSplash(activity: Activity): Boolean {
        val simpleName = activity.javaClass.simpleName.lowercase()
        val isSplashName = simpleName.contains("splash") ||
                simpleName.contains("boot") ||
                simpleName.contains("start") ||
                simpleName.contains("init")
        if (!isSplashName) return false

        val root = activity.window?.decorView ?: return true
        val clickables = mutableListOf<Pair<View, String>>()
        collectClickablesWithText(root, clickables)
        return clickables.isEmpty()
    }

    private fun hidePrimarySplashVisually(activity: Activity) {
        try {
            activity.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                decorView.alpha = 0f
            }
            Log.i(TAG, "Primary splash visually hidden on ${activity.javaClass.simpleName}")
        } catch (e: Exception) {
            Log.w(TAG, "Could not hide primary splash: ${e.message}")
        }
    }

    private fun restoreVisibility(activity: Activity) {
        try {
            activity.window?.decorView?.let {
                if (it.alpha < 1f) it.alpha = 1f
            }
        } catch (ignored: Exception) {
        }
    }

    private fun markMainScreenReached(prefix: String) {
        if (mainScreenReached.add(prefix)) {
            prefs().edit().putBoolean("pending_replay_$prefix", false).apply()
            Log.i(TAG, "Main screen reached for $prefix; recording/replay stopped.")
        }
    }

    private fun isMainContentActivity(activity: Activity): Boolean {
        val simpleName = activity.javaClass.simpleName.lowercase()
        val mainKeywords = listOf("main", "home", "dashboard", "player", "channel", "catalog", "menu", "live", "vod")
        val preLoginKeywords = listOf("splash", "welcome", "intro", "onboarding", "login", "auth", "register", "trial", "start", "init", "boot")

        if (preLoginKeywords.any { simpleName.contains(it) }) {
            return false
        }
        if (mainKeywords.any { simpleName.contains(it) }) {
            return true
        }

        val root = activity.window?.decorView ?: return false
        return hasMainContentWidget(root)
    }

    private fun hasMainContentWidget(view: View): Boolean {
        if (!view.isShown) return false
        val className = view.javaClass.name.lowercase()
        if (className.contains("recyclerview") ||
            className.contains("bottomnavigation") ||
            className.contains("tablayout") ||
            className.contains("navigationview") ||
            className.contains("exoplayer") ||
            className.contains("ijkvideo")
        ) {
            return true
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (hasMainContentWidget(view.getChildAt(i))) return true
            }
        }
        return false
    }

    private fun scheduleReplay(activity: Activity, prefix: String, attempt: Int) {
        if (activity.isFinishing || activity.isDestroyed || mainScreenReached.contains(prefix)) return
        val delayMs = if (attempt == 0) 500L else 700L
        mainHandler.postDelayed({
            if (activity.isFinishing || activity.isDestroyed || mainScreenReached.contains(prefix)) return@postDelayed
            if (isMainContentActivity(activity)) {
                restoreVisibility(activity)
                markMainScreenReached(prefix)
                return@postDelayed
            }
            val executed = tryReplayOrSmartSkip(activity, prefix)
            if (!executed && attempt < 10) {
                scheduleReplay(activity, prefix, attempt + 1)
            }
        }, delayMs)
    }

    private fun tryReplayOrSmartSkip(activity: Activity, prefix: String): Boolean {
        val root = activity.window?.decorView ?: return false
        val activityName = activity.javaClass.name
        val stepsJson = prefs().getString("steps_$prefix", null)

        if (!stepsJson.isNullOrBlank()) {
            try {
                val arr = JSONArray(stepsJson)
                val done = replayedStepIndices.getOrPut(prefix) { mutableSetOf() }
                for (i in 0 until arr.length()) {
                    if (done.contains(i)) continue
                    val step = arr.getJSONObject(i)
                    val stepAct = step.optString("activity", "")
                    if (stepAct.isNotEmpty() && stepAct != activityName) continue

                    val viewIdName = step.optString("viewIdName", "")
                    val text = step.optString("text", "")
                    val target = findMatchingClickable(root, viewIdName, text)
                    if (target != null && target.isShown) {
                        done.add(i)
                        Log.i(TAG, "Auto-replaying pre-main step $i on $activityName (text=$text, id=$viewIdName)")
                        target.performClick()
                        if (done.size >= arr.length()) {
                            prefs().edit().putBoolean("pending_replay_$prefix", false).apply()
                        }
                        return true
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error parsing recorded welcome steps: ${e.message}")
            }
        }

        val clickables = mutableListOf<Pair<View, String>>()
        collectClickablesWithText(root, clickables)
        if (clickables.isEmpty()) {
            return false
        }

        val trialKeywords = listOf("teste", "testar", "trial", "grátis", "gratis", "experimentar", "demo", "convidado", "guest", "pular", "skip", "continuar", "iniciar", "começar", "comecar")
        val accountKeywords = listOf("login", "entrar", "criar conta", "cadastrar", "register", "sign in", "conta")

        val trialCandidate = clickables.firstOrNull { (_, txt) ->
            val l = txt.lowercase()
            trialKeywords.any { l.contains(it) }
        }
        val hasAccountSibling = clickables.any { (_, txt) ->
            val l = txt.lowercase()
            accountKeywords.any { l.contains(it) }
        }

        if (trialCandidate != null && (hasAccountSibling || clickables.size == 1) && trialCandidate.first.isShown) {
            Log.i(TAG, "Smart welcome skip clicked: ${trialCandidate.second}")
            trialCandidate.first.performClick()
            prefs().edit().putBoolean("pending_replay_$prefix", false).apply()
            return true
        }

        return false
    }

    private fun findMatchingClickable(view: View, targetIdName: String, targetText: String): View? {
        if (!view.isShown) return null
        if (view.isClickable) {
            val idMatch = if (targetIdName.isNotEmpty() && view.id != View.NO_ID) {
                try { view.resources.getResourceEntryName(view.id) == targetIdName } catch (e: Exception) { false }
            } else false
            val textMatch = if (targetText.isNotEmpty()) extractViewText(view).trim().equals(targetText, ignoreCase = true) else false
            if ((targetIdName.isNotEmpty() && idMatch) || (targetText.isNotEmpty() && textMatch)) return view
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findMatchingClickable(view.getChildAt(i), targetIdName, targetText)
                if (found != null) return found
            }
        }
        return null
    }

    private fun findMatchingClickable(view: View, targetIdName: String, targetText: String): View? {
        if (!view.isShown) return null
        if (view.isClickable) {
            val idMatch = if (targetIdName.isNotEmpty() && view.id != View.NO_ID) {
                try { view.resources.getResourceEntryName(view.id) == targetIdName } catch (e: Exception) { false }
            } else false
            val textMatch = if (targetText.isNotEmpty()) extractViewText(view).trim().equals(targetText, ignoreCase = true) else false
            if ((targetIdName.isNotEmpty() && idMatch) || (targetText.isNotEmpty() && textMatch)) return view
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findMatchingClickable(view.getChildAt(i), targetIdName, targetText)
                if (found != null) return found
            }
        }
        return null
    }

    private fun collectClickablesWithText(view: View, out: MutableList<Pair<View, String>>) {
if (!view.isShown) return
if (view.isClickable) {
val txt = extractViewText(view).trim()
if (txt.isNotEmpty()) {
out.add(view to txt)
}
}
if (view is ViewGroup) {
for (i in 0 until view.childCount) {
collectClickablesWithText(view.getChildAt(i), out)
}
}
}
private fun extractViewText(view: View): String {
if (view is TextView) {
return view.text?.toString() ?: ""
}
if (view is ViewGroup) {
val sb = StringBuilder()
for (i in 0 until view.childCount) {
val childText = extractViewText(view.getChildAt(i)).trim()
if (childText.isNotEmpty()) {
if (sb.isNotEmpty()) sb.append(" ")
sb.append(childText)
}
}
return sb.toString()
}
return view.contentDescription?.toString() ?: ""
}
}
