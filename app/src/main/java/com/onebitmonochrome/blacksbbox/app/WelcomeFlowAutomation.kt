package com.onebitmonochrome.blacksbbox.app

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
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
    private const val RECORD_WINDOW_MS = 45_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val processStartTimes = mutableMapOf<String, Long>()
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
        val startTime = processStartTimes.getOrPut(prefix) {
            replayedStepIndices.remove(prefix)
            now
        }

        if (now - startTime > RECORD_WINDOW_MS) {
            return
        }

        val p = prefs()
        val isPendingReplay = p.getBoolean("pending_replay_$prefix", false) &&
                (now - p.getLong("pending_replay_ts_$prefix", 0L) < 10 * 60_000L)

        if (isPendingReplay) {
            scheduleReplay(activity, userId, packageName, prefix, 0)
        } else {
            attachTouchRecorder(activity, prefix)
        }
    }

    private fun scheduleReplay(
        activity: Activity,
        userId: Int,
        packageName: String,
        prefix: String,
        attempt: Int
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val delayMs = if (attempt == 0) 450L else 650L
        mainHandler.postDelayed({
            if (activity.isFinishing || activity.isDestroyed) return@postDelayed
            val executed = tryReplayOrSmartSkip(activity, prefix)
            if (!executed && attempt < 6) {
                scheduleReplay(activity, userId, packageName, prefix, attempt + 1)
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
        if (clickables.size >= 2) {
            val trialKeywords = listOf("teste", "testar", "trial", "grátis", "gratis", "experimentar", "demo", "convidado", "guest", "pular", "skip")
            val accountKeywords = listOf("login", "entrar", "criar conta", "cadastrar", "register", "sign in", "conta")

            val trialCandidate = clickables.firstOrNull { (_, txt) ->
                val l = txt.lowercase()
                trialKeywords.any { l.contains(it) }
            }
            val hasAccountSibling = clickables.any { (_, txt) ->
                val l = txt.lowercase()
                accountKeywords.any { l.contains(it) }
            }

            if (trialCandidate != null && hasAccountSibling && trialCandidate.first.isShown) {
                trialCandidate.first.performClick()
                prefs().edit().putBoolean("pending_replay_$prefix", false).apply()
                return true
            }
        }

        return false
    }

    private fun attachTouchRecorder(activity: Activity, prefix: String) {
        val window = activity.window ?: return
        val currentCallback = window.callback ?: return
        if (currentCallback is RecordingWindowCallback) return
        window.callback = RecordingWindowCallback(currentCallback, activity, prefix)
    }

    private class RecordingWindowCallback(
        private val delegate: Window.Callback,
        private val activity: Activity,
        private val prefix: String
    ) : Window.Callback by delegate {

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_UP) {
                try {
                    recordTouchIfClickable(event.rawX.toInt(), event.rawY.toInt())
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to inspect touch: ${e.message}")
                }
            }
            return delegate.dispatchTouchEvent(event)
        }

        private fun recordTouchIfClickable(rawX: Int, rawY: Int) {
            val now = System.currentTimeMillis()
            val start = processStartTimes[prefix] ?: return
            if (now - start > RECORD_WINDOW_MS) return

            val root = activity.window?.decorView ?: return
            val hit = findDeepestClickableAt(root, rawX, rawY) ?: return
            val label = extractViewText(hit).trim()
            val idName = try {
                if (hit.id != View.NO_ID) activity.resources.getResourceEntryName(hit.id) else ""
            } catch (e: Exception) {
                ""
            }
            if (label.isEmpty() && idName.isEmpty()) return

            val p = prefs()
            val sessionKey = "rec_session_$prefix"
            val existingArr = if (p.getLong(sessionKey, 0L) == start) {
                JSONArray(p.getString("steps_$prefix", "[]") ?: "[]")
            } else {
                JSONArray()
            }

            if (existingArr.length() >= 6) return

            val activityName = activity.javaClass.name
            if (existingArr.length() > 0) {
                val last = existingArr.getJSONObject(existingArr.length() - 1)
                if (last.optString("activity") == activityName &&
                    last.optString("text") == label &&
                    last.optString("viewIdName") == idName
                ) {
                    return
                }
            }

            val stepObj = JSONObject().apply {
                put("activity", activityName)
                put("text", label)
                put("viewIdName", idName)
            }
            existingArr.put(stepObj)
            p.edit()
                .putLong(sessionKey, start)
                .putString("steps_$prefix", existingArr.toString())
                .apply()
        }
    }

    private fun findDeepestClickableAt(view: View, rawX: Int, rawY: Int): View? {
        if (!view.isShown) return null
        val rect = Rect()
        if (!view.getGlobalVisibleRect(rect) || !rect.contains(rawX, rawY)) return null

        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                val childHit = findDeepestClickableAt(view.getChildAt(i), rawX, rawY)
                if (childHit != null) return childHit
            }
        }
        return if (view.isClickable) view else null
    }

    private fun findMatchingClickable(view: View, targetIdName: String, targetText: String): View? {
        if (!view.isShown) return null
        if (view.isClickable) {
            val idMatch = if (targetIdName.isNotEmpty() && view.id != View.NO_ID) {
                try {
                    view.resources.getResourceEntryName(view.id) == targetIdName
                } catch (e: Exception) {
                    false
                }
            } else {
                false
            }
            val textMatch = if (targetText.isNotEmpty()) {
                extractViewText(view).trim().equals(targetText, ignoreCase = true)
            } else {
                false
            }
if ((targetIdName.isNotEmpty() && idMatch) || (targetText.isNotEmpty() && textMatch)) {
return view
}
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
