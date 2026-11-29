package com.donseba.kangonav

import android.app.Activity
import android.app.ActivityView
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * Another app on the Home map panel instead of the own navigation (Settings > Navigatie >
 * Kaartvlak): Organic Maps, OsmAnd, Google Maps, or any other app with an icon. The Mapbox map is
 * then never made, so it costs no memory.
 *
 * The system version on Android 9 to 11 runs the app inside the panel, on a virtual display
 * (Android's hidden ActivityView, see hidden-api-stubs), so it carries on while another screen is
 * up. The view lives here rather than in the screen and moves into the new screen when that is
 * rebuilt (light/dark, colour, language), so the app isn't restarted at every sunset. Where that
 * can't be done (the standard version, Android 12 and later, firmware without activities on other
 * displays) the panel shows the app's icon: a tap opens it full screen.
 */
object MapAppPanel {
    private const val TAG = "MapAppPanel"
    private const val FORCE_RESIZABLE = "force_resizable_activities"

    private var view: ActivityView? = null
    private var pkg: String? = null
    private var ready = false

    // Puts the tap-to-open card in place when the app can't be started in the panel after all.
    private var fallback: (() -> Unit)? = null

    /** Whether this unit lets the launcher run another app inside the panel. */
    fun canEmbed(context: Context): Boolean =
        SystemRights.isSystemUser() &&
            Build.VERSION.SDK_INT in Build.VERSION_CODES.P..Build.VERSION_CODES.R &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)

    /** Fills [host] with [packageName]: inside the panel when the unit allows it, else its tap-to-open card. */
    fun show(activity: Activity, host: FrameLayout, packageName: String) {
        if (!(canEmbed(activity) && embed(activity, host, packageName))) {
            release()
            host.addView(card(activity, packageName), 0, match())
        }
        host.addView(CornerMask(activity), match())
    }

    /**
     * Rounds the panel's corners like the other tiles. The app's picture is a surface of its own that
     * ignores the view's rounded outline, so the corners are painted over in the page's colour (light
     * or dark, from [context]'s theme). It takes no touches: they go through to the app below.
     */
    private class CornerMask(context: Context) : View(context) {
        private val radius = context.resources.getDimension(R.dimen.corner)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.bg) }
        private val path = Path()

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            path.reset()
            path.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, Path.Direction.CW)
            path.fillType = Path.FillType.INVERSE_WINDING // everything outside the rounded rectangle
        }

        override fun onDraw(canvas: Canvas) = canvas.drawPath(path, paint)
    }

    private fun embed(activity: Activity, host: FrameLayout, packageName: String): Boolean = try {
        if (packageName != pkg) release()
        // The application's context, not the screen's: the view outlives a rebuilt screen.
        val v = view ?: ActivityView(activity.applicationContext).also { created ->
            created.setCallback(object : ActivityView.StateCallback() {
                override fun onActivityViewReady(view: ActivityView) {
                    ready = true
                    start()
                }

                override fun onActivityViewDestroyed(view: ActivityView) {
                    ready = false
                }
            })
            view = created
            pkg = packageName
        }
        (v.parent as? ViewGroup)?.removeView(v)
        host.addView(v, 0, match())
        fallback = {
            host.post {
                (view?.parent as? ViewGroup)?.removeView(view)
                release()
                host.addView(card(activity, packageName), 0, match())
            }
        }
        true
    } catch (e: Throwable) { // firmware without (this) ActivityView, or without the right to it
        Log.w(TAG, "can't embed $packageName", e)
        release()
        false
    }

    /** Brings the app to the front of the panel; it starts again if it was closed. */
    fun refresh() {
        if (ready) start()
    }

    private fun start() {
        val v = view ?: return
        val name = pkg ?: return
        val intent = v.context.packageManager.getLaunchIntentForPackage(name)
        if (intent == null) {
            fallback?.invoke()
            return
        }
        try {
            v.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Log.w(TAG, "can't start $name in the panel", e)
            fallback?.invoke()
        }
    }

    /** Takes the panel out of the screen being rebuilt; the app keeps running for the next one. */
    fun detach() {
        fallback = null
        view?.let { (it.parent as? ViewGroup)?.removeView(it) }
    }

    /**
     * Ends the app in the panel: another choice in Settings, or the screen is gone for good. Best
     * called while the view is still on screen (see ShellActivity.followDayNight).
     */
    fun release() {
        fallback = null
        val v = view ?: return
        view = null
        pkg = null
        // Only a view that got its display has anything to release (Android throws otherwise).
        if (ready) {
            // Android 9 moves what was on a released display onto the main screen, in front of the
            // launcher; close the panel's app first, as swiping it out of the recent apps would.
            // Android 10 and later close it themselves.
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P) closeTasks(v)
            runCatching { v.release() }.onFailure {
                // Off screen, Android 9 trips over the view's tap region before it lets go of the
                // display, and the app would run on unseen: let go of the display directly.
                Log.w(TAG, "release off screen: ${it.message}")
                runCatching { display(v)?.release() }.onFailure { e -> Log.w(TAG, "can't release the panel's display", e) }
            }
        }
        (v.parent as? ViewGroup)?.removeView(v)
        ready = false
    }

    // The view's own virtual display (private in ActivityView; the system version may look).
    private fun display(v: ActivityView): VirtualDisplay? =
        ActivityView::class.java.getDeclaredField("mVirtualDisplay").apply { isAccessible = true }.get(v) as? VirtualDisplay

    /** Closes every task on [v]'s display (Android 9's hidden stack calls; the system version may). */
    private fun closeTasks(v: ActivityView) {
        runCatching {
            val displayId = display(v)?.display?.displayId ?: return
            val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
            val removeTask = am.javaClass.getMethod("removeTask", Int::class.javaPrimitiveType)
            val stacks = am.javaClass.getMethod("getAllStackInfos").invoke(am) as List<*>
            for (stack in stacks.filterNotNull()) {
                if (stack.javaClass.getField("displayId").getInt(stack) != displayId) continue
                for (task in stack.javaClass.getField("taskIds").get(stack) as IntArray) removeTask.invoke(am, task)
            }
        }.onFailure { Log.w(TAG, "can't close the panel's app", it) }
    }

    /**
     * Lets every app be resized, so apps that don't say so themselves still open inside the panel.
     * Android only reads it when it starts: true when it changed now, and the unit needs a restart.
     */
    fun allowAllResizable(context: Context): Boolean {
        val resolver = context.contentResolver
        if (Settings.Global.getInt(resolver, FORCE_RESIZABLE, 0) == 1) return false
        return runCatching { Settings.Global.putInt(resolver, FORCE_RESIZABLE, 1) }.getOrDefault(false)
    }

    /**
     * kanGOnav without a licence has no built-in map: the panel asks for an app of your choice or a
     * licence, and a tap opens Settings > Navigatie where both are.
     */
    fun showChoice(activity: Activity, host: FrameLayout) {
        release()
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(48), 0, dp(48), 0)
            setBackgroundResource(R.drawable.bg_plain_ripple)
            setOnClickListener { activity.startActivity(navigationSettings(activity)) }
            addView(
                ImageView(activity).apply {
                    setImageDrawable(activity.getDrawable(R.drawable.ic_map)?.mutate()?.apply { setTint(ContextCompat.getColor(activity, R.color.text_secondary)) })
                },
                LinearLayout.LayoutParams(dp(96), dp(96)),
            )
            addView(
                TextView(activity).apply {
                    text = activity.getString(R.string.map_panel_choose)
                    textSize = 20f
                    setTextColor(ContextCompat.getColor(activity, R.color.text))
                    gravity = Gravity.CENTER
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(16)
                },
            )
        }
        host.addView(card, 0, match())
        host.addView(CornerMask(activity), match())
    }

    /** The app's icon and "Tik om … te openen": opens it full screen. */
    private fun card(activity: Activity, packageName: String): View {
        val apps = Apps(activity)
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_plain_ripple)
            setOnClickListener { apps.launch(packageName) }
            addView(
                ImageView(activity).apply {
                    setImageDrawable(runCatching { activity.packageManager.getApplicationIcon(packageName) }.getOrNull())
                },
                LinearLayout.LayoutParams(dp(96), dp(96)),
            )
            addView(
                TextView(activity).apply {
                    text = activity.getString(R.string.map_panel_tap, apps.label(packageName))
                    textSize = 20f
                    setTextColor(ContextCompat.getColor(activity, R.color.text))
                    gravity = Gravity.CENTER
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(16)
                },
            )
        }
    }

    private fun match() = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
}
