package dev.tuckcue.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.RemoteViews
import dev.tuckcue.app.MainActivity
import dev.tuckcue.app.R

/** Four capture buttons on the home screen. It reads nothing from the library. */
class CaptureWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val views = RemoteViews(context.packageName, R.layout.widget_capture)
        listOf(R.id.widget_note to "note", R.id.widget_task to "task", R.id.widget_record to "record", R.id.widget_ask to "ask")
            .forEach { (button, route) ->
                val open = Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    // Distinct data keeps the four PendingIntents apart.
                    .setData(Uri.parse("tuckcue://widget/$route")).putExtra(MainActivity.EXTRA_ROUTE, route)
                views.setOnClickPendingIntent(
                    button,
                    PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
                )
            }
        manager.updateAppWidget(ids, views)
    }
}
