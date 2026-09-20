package gustian.multiwallpaper

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import android.widget.Toast

class MediaModeWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_TOGGLE_HOME = "gustian.multiwallpaper.ACTION_TOGGLE_HOME"
        const val ACTION_TOGGLE_LOCK = "gustian.multiwallpaper.ACTION_TOGGLE_LOCK"

        fun updateAllWidgets(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(context, MediaModeWidget::class.java))
            val provider = MediaModeWidget()
            for (id in ids) {
                provider.updateAppWidget(context, manager, id)
            }
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (appWidgetId in appWidgetIds) {
            updateAppWidget(context, appWidgetManager, appWidgetId)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val appWidgetManager = AppWidgetManager.getInstance(context) ?: return

        when (intent.action) {
            ACTION_TOGGLE_HOME -> {
                val homePrefs = context.getSharedPreferences("multi_wallpaper_prefs", Context.MODE_PRIVATE)
                val currentMode = homePrefs.getString("media_mode", "PHOTO_ONLY") ?: "PHOTO_ONLY"
                val newMode = if (currentMode == "VIDEO_ONLY") "PHOTO_ONLY" else "VIDEO_ONLY"

                homePrefs.edit()
                    .putString("media_mode", newMode)
                    .putBoolean("force_reload_trigger", true)
                    .apply()

                updateAllWidgets(context)

                val modeLabel = if (newMode == "VIDEO_ONLY") "Video Only" else "Photo Only"
                Toast.makeText(context, "Home: $modeLabel", Toast.LENGTH_SHORT).show()
            }

            ACTION_TOGGLE_LOCK -> {
                val lockPrefs = context.getSharedPreferences("multi_wallpaper_prefs_lock", Context.MODE_PRIVATE)
                val currentMode = lockPrefs.getString("media_mode", "PHOTO_ONLY") ?: "PHOTO_ONLY"
                val newMode = if (currentMode == "VIDEO_ONLY") "PHOTO_ONLY" else "VIDEO_ONLY"

                lockPrefs.edit()
                    .putString("media_mode", newMode)
                    .putBoolean("force_reload_trigger", true)
                    .apply()

                updateAllWidgets(context)

                val modeLabel = if (newMode == "VIDEO_ONLY") "Video Only" else "Photo Only"
                Toast.makeText(context, "Lock: $modeLabel", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun updateAppWidget(context: Context, appWidgetManager: AppWidgetManager, appWidgetId: Int) {
        try {
            val homePrefs = context.getSharedPreferences("multi_wallpaper_prefs", Context.MODE_PRIVATE)
            val isHomeVideo = (homePrefs.getString("media_mode", "PHOTO_ONLY") ?: "PHOTO_ONLY") == "VIDEO_ONLY"

            val lockPrefs = context.getSharedPreferences("multi_wallpaper_prefs_lock", Context.MODE_PRIVATE)
            val isLockVideo = (lockPrefs.getString("media_mode", "PHOTO_ONLY") ?: "PHOTO_ONLY") == "VIDEO_ONLY"

            val views = RemoteViews(context.packageName, R.layout.media_mode_widget)

            // 1. Setup Home Toggle
            views.setImageViewResource(
                R.id.img_home_mode,
                if (isHomeVideo) R.drawable.ic_widget_video else R.drawable.ic_widget_photo
            )
            val homeIntent = Intent(context, MediaModeWidget::class.java).apply {
                action = ACTION_TOGGLE_HOME
            }
            val homePendingIntent = PendingIntent.getBroadcast(
                context,
                1001,
                homeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btn_home_toggle, homePendingIntent)

            // 2. Setup Lock Toggle
            views.setImageViewResource(
                R.id.img_lock_mode,
                if (isLockVideo) R.drawable.ic_widget_video else R.drawable.ic_widget_photo
            )
            val lockIntent = Intent(context, MediaModeWidget::class.java).apply {
                action = ACTION_TOGGLE_LOCK
            }
            val lockPendingIntent = PendingIntent.getBroadcast(
                context,
                1002,
                lockIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btn_lock_toggle, lockPendingIntent)

            appWidgetManager.updateAppWidget(appWidgetId, views)
        } catch (e: Exception) {
            android.util.Log.e("MediaModeWidget", "Error updating widget $appWidgetId", e)
        }
    }
}
