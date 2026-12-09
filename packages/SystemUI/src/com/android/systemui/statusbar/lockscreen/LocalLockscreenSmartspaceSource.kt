/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.systemui.statusbar.lockscreen

import android.app.AlarmManager
import android.app.smartspace.SmartspaceAction
import android.app.smartspace.SmartspaceTarget
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Resources
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.UserManager
import android.provider.AlarmClock
import android.provider.Settings
import android.text.format.DateFormat
import android.text.TextUtils
import android.text.format.DateUtils
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import com.android.internal.util.lunaris.OmniJawsClient
import com.android.systemui.plugins.keyguard.data.model.WeatherData
import com.android.systemui.res.R
import com.android.systemui.settings.UserTracker
import com.android.systemui.util.time.SystemClock
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local fallback Smartspace source for lockscreen Flashlight, Google Weather widget,
 * and next Alarm when a system Smartspace service (e.g. Android System Intelligence) is absent.
 */
internal class LocalLockscreenSmartspaceSource(
    private val context: Context,
    private val handler: Handler,
    private val userTracker: UserTracker,
    private val systemClock: SystemClock,
    private val onChanged: () -> Unit,
) {
    private val cameraManager: CameraManager? = context.getSystemService(CameraManager::class.java)
    private var started = false
    private var torchCameraId: String? = null
    private var torchEnabled = false
    private var torchRegistered = false
    private var receiverRegistered = false
    private var weatherText: String? = null
    private var weatherIcon: Bitmap? = null
    private var weatherBmpGen = 0
    private var weatherExtras: Bundle? = null
    private var omniJawsActive = false
    private var omniJawsObserverRegistered = false
    private var omniJawsContentObserverRegistered = false
    private var omniJawsContentObserverCtx: Context? = null
    private val omniJawsQuerySeq = AtomicInteger(0)
    private val omniJawsObserver =
        object : OmniJawsClient.OmniJawsObserver {
            override fun weatherUpdated() {
                refreshOmniJawsAsync()
            }

            override fun weatherError(errorReason: Int) {
                if (errorReason == OmniJawsClient.EXTRA_ERROR_DISABLED) {
                    omniJawsQuerySeq.incrementAndGet()
                    handler.post {
                        if (!started) return@post
                        val wasActive = omniJawsActive
                        omniJawsActive = false
                        weatherText = null
                        weatherIcon = null
                        weatherBmpGen = 0
                        weatherExtras = null
                        bindWeatherWidgetIfReady()
                        if (wasActive) onChanged()
                    }
                }
            }
        }
    private val omniJawsContentObserver =
        object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                refreshOmniJawsAsync()
            }
        }
    private var widgetHost: WeatherWidgetHost? = null
    private var widgetHostView: WeatherWidgetHostView? = null
    private var widgetId = -1
    private var widgetBound = false
    private var widgetListening = false

    private val torchCallback =
        object : CameraManager.TorchCallback() {
            override fun onTorchModeUnavailable(cameraId: String) {
                if (!started) return
                if (cameraId == torchCameraId) {
                    torchEnabled = false
                    onChanged()
                }
            }

            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                if (!started) return
                if (enabled || torchCameraId == null || cameraId == torchCameraId) {
                    torchCameraId = cameraId
                    torchEnabled = enabled
                    onChanged()
                }
            }
        }

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (!started) return
                when (intent?.action) {
                    Intent.ACTION_USER_UNLOCKED -> refreshWeatherSource()
                    AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED,
                    Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED,
                    Intent.ACTION_LOCALE_CHANGED -> onChanged()
                }
            }
        }

    fun start() {
        if (started) return
        started = true
        try {
            if (cameraManager != null) {
                cameraManager.registerTorchCallback(torchCallback, handler)
                torchRegistered = true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to register torch callback", t)
        }
        try {
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_USER_UNLOCKED)
                    addAction(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED)
                    addAction(Intent.ACTION_TIME_CHANGED)
                    addAction(Intent.ACTION_TIMEZONE_CHANGED)
                    addAction(Intent.ACTION_LOCALE_CHANGED)
                }
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            receiverRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to register local smartspace receiver", t)
        }
        registerOmniJawsBroadcastObserver()
        refreshWeatherSource()
        onChanged()
    }

    fun stop() {
        if (!started) return
        started = false
        omniJawsQuerySeq.incrementAndGet()
        if (torchRegistered && cameraManager != null) {
            try {
                cameraManager.unregisterTorchCallback(torchCallback)
            } catch (_: Throwable) {}
        }
        torchRegistered = false
        torchEnabled = false
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Throwable) {}
        }
        receiverRegistered = false
        unregisterOmniJawsObservers()
        omniJawsActive = false
        weatherExtras = null
        unbindWeatherWidget()
    }

    fun onUserChanged() {
        if (!started) return
        omniJawsQuerySeq.incrementAndGet()
        unregisterOmniJawsContentObserver()
        unbindWeatherWidget()
        omniJawsActive = false
        weatherExtras = null
        refreshWeatherSource()
        onChanged()
    }

    private fun registerOmniJawsBroadcastObserver() {
        if (omniJawsObserverRegistered) return
        try {
            OmniJawsClient.get().addObserver(context, omniJawsObserver)
            omniJawsObserverRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to register OmniJaws broadcast observer", t)
        }
    }

    private fun registerOmniJawsContentObserverIfUnlocked(userCtx: Context) {
        if (omniJawsContentObserverRegistered) return
        val um = userCtx.getSystemService(UserManager::class.java)
        if (um != null && !um.isUserUnlocked) return
        val client = OmniJawsClient.get()
        if (!client.isOmniJawsServiceInstalled(userCtx)) return
        try {
            userCtx.contentResolver.registerContentObserver(
                OmniJawsClient.SETTINGS_URI,
                false,
                omniJawsContentObserver,
            )
            userCtx.contentResolver.registerContentObserver(
                OmniJawsClient.WEATHER_URI,
                false,
                omniJawsContentObserver,
            )
            omniJawsContentObserverRegistered = true
            omniJawsContentObserverCtx = userCtx
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to register OmniJaws content observer", t)
        }
    }

    private fun unregisterOmniJawsContentObserver() {
        if (omniJawsContentObserverRegistered) {
            try {
                omniJawsContentObserverCtx?.contentResolver?.unregisterContentObserver(
                    omniJawsContentObserver
                )
            } catch (_: Throwable) {}
        }
        omniJawsContentObserverRegistered = false
        omniJawsContentObserverCtx = null
    }

    private fun unregisterOmniJawsObservers() {
        unregisterOmniJawsContentObserver()
        if (omniJawsObserverRegistered) {
            try {
                OmniJawsClient.get().removeObserver(context, omniJawsObserver)
            } catch (_: Throwable) {}
        }
        omniJawsObserverRegistered = false
    }

    private fun refreshWeatherSource() {
        if (!started) return
        val userCtx = userTracker.userContext
        val um = userCtx.getSystemService(UserManager::class.java)
        if (um != null && !um.isUserUnlocked) return
        registerOmniJawsBroadcastObserver()
        registerOmniJawsContentObserverIfUnlocked(userCtx)
        val client = OmniJawsClient.get()
        if (client.isOmniJawsServiceInstalled(userCtx)) {
            client.weatherInfo?.let { cached ->
                val text = buildOmniJawsText(cached)
                if (!text.isNullOrBlank()) {
                    val icon = drawableToBitmap(
                        client.getWeatherConditionImage(userCtx, cached.conditionCode)
                    )
                    val extras = buildWeatherDataBundle(cached)
                    val bmpGen = icon?.generationId ?: 0
                    omniJawsActive = true
                    if (text != weatherText || bmpGen != weatherBmpGen || extras != weatherExtras) {
                        weatherText = text
                        weatherIcon = icon
                        weatherBmpGen = bmpGen
                        weatherExtras = extras
                        onChanged()
                    }
                }
            }
            refreshOmniJawsAsync()
        } else {
            bindWeatherWidgetIfReady()
        }
    }

    private fun refreshOmniJawsAsync() {
        if (!started) return
        val userCtx = userTracker.userContext
        val um = userCtx.getSystemService(UserManager::class.java)
        if (um != null && !um.isUserUnlocked) return
        val seq = omniJawsQuerySeq.incrementAndGet()
        Thread {
            val client = OmniJawsClient.get()
            val enabled = client.isOmniJawsEnabled(userCtx)
            if (!enabled) {
                handler.post {
                    if (!started || seq != omniJawsQuerySeq.get()) return@post
                    if (omniJawsActive) {
                        omniJawsActive = false
                        weatherText = null
                        weatherIcon = null
                        weatherBmpGen = 0
                        weatherExtras = null
                        bindWeatherWidgetIfReady()
                        onChanged()
                    } else {
                        bindWeatherWidgetIfReady()
                    }
                }
                return@Thread
            }
            client.queryWeather(userCtx)
            val info = client.weatherInfo
            val text = info?.let(::buildOmniJawsText)
            val icon =
                if (!text.isNullOrBlank() && info != null) {
                    drawableToBitmap(client.getWeatherConditionImage(userCtx, info.conditionCode))
                } else {
                    null
                }
            val extras = if (!text.isNullOrBlank() && info != null) buildWeatherDataBundle(info) else null
            handler.post {
                if (!started || seq != omniJawsQuerySeq.get()) return@post
                if (widgetBound) {
                    unbindWeatherWidget()
                }
                omniJawsActive = true
                if (text.isNullOrBlank()) return@post
                val bmpGen = icon?.generationId ?: 0
                if (text == weatherText && bmpGen == weatherBmpGen && extras == weatherExtras) return@post
                weatherText = text
                weatherIcon = icon
                weatherBmpGen = bmpGen
                weatherExtras = extras
                onChanged()
            }
        }.start()
    }

    private fun buildOmniJawsText(info: OmniJawsClient.WeatherInfo): String? {
        if (TextUtils.isEmpty(info.temp)) return null
        return buildString {
            append(info.temp)
            if (!TextUtils.isEmpty(info.tempUnits)) append(info.tempUnits)
        }.takeIf { it.isNotBlank() }
    }

    private fun buildWeatherDataBundle(info: OmniJawsClient.WeatherInfo): Bundle? {
        val tempInt = info.temp?.trim()?.toIntOrNull() ?: return null
        val useCelsius = info.tempUnits?.contains("F", ignoreCase = true) != true
        return Bundle().apply {
            putString(WeatherData.DESCRIPTION_KEY, info.condition ?: "")
            putInt(WeatherData.STATE_KEY, mapConditionCodeToWeatherState(info.conditionCode).id)
            putBoolean(WeatherData.USE_CELSIUS_KEY, useCelsius)
            putString(WeatherData.TEMPERATURE_KEY, tempInt.toString())
        }
    }

    private fun mapConditionCodeToWeatherState(code: Int): WeatherData.WeatherStateIcon {
        return when (code) {
            0 -> WeatherData.WeatherStateIcon.TORNADO
            1, 2 -> WeatherData.WeatherStateIcon.TROPICAL_STORM_HURRICANE
            3, 4, 37, 38, 39, 45, 47 -> WeatherData.WeatherStateIcon.STRONG_TSTORMS
            5, 6, 7, 10, 35 -> WeatherData.WeatherStateIcon.WINTRY_MIX_RAIN_SNOW
            8, 9 -> WeatherData.WeatherStateIcon.DRIZZLE
            11, 12 -> WeatherData.WeatherStateIcon.SHOWERS_RAIN
            13, 14, 42, 46 -> WeatherData.WeatherStateIcon.FLURRIES
            15 -> WeatherData.WeatherStateIcon.BLOWING_SNOW
            16, 41, 43 -> WeatherData.WeatherStateIcon.HEAVY_SNOW
            17, 18 -> WeatherData.WeatherStateIcon.SLEET_HAIL
            19, 20, 21, 22 -> WeatherData.WeatherStateIcon.HAZE_FOG_DUST_SMOKE
            23, 24 -> WeatherData.WeatherStateIcon.WINDY_BREEZY
            25, 26 -> WeatherData.WeatherStateIcon.CLOUDY
            27 -> WeatherData.WeatherStateIcon.MOSTLY_CLOUDY_NIGHT
            28 -> WeatherData.WeatherStateIcon.MOSTLY_CLOUDY_DAY
            29 -> WeatherData.WeatherStateIcon.PARTLY_CLOUDY_NIGHT
            30 -> WeatherData.WeatherStateIcon.PARTLY_CLOUDY
            31, 33 -> WeatherData.WeatherStateIcon.CLEAR_NIGHT
            32, 34, 36 -> WeatherData.WeatherStateIcon.SUNNY
            40 -> WeatherData.WeatherStateIcon.HEAVY_RAIN
            44 -> WeatherData.WeatherStateIcon.PARTLY_CLOUDY
            else -> WeatherData.WeatherStateIcon.UNKNOWN_ICON
        }
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap? {
        if (drawable is BitmapDrawable && drawable.bitmap != null) return drawable.bitmap
        val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 64
        val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 64
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }

    fun turnOffFlashlight() {
        val cm = cameraManager ?: return
        try {
            var id = torchCameraId
            if (id == null) {
                for (candidate in cm.cameraIdList) {
                    val chars = cm.getCameraCharacteristics(candidate)
                    val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                    val facing = chars.get(CameraCharacteristics.LENS_FACING)
                    if (hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK) {
                        id = candidate
                        break
                    }
                }
            }
            if (id != null) {
                cm.setTorchMode(id, false)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to turn off flashlight", t)
        }
    }

    fun buildTargets(includeWeather: Boolean): List<SmartspaceTarget> {
        if (!started) return emptyList()
        val result = ArrayList<SmartspaceTarget>()
        val userHandle = userTracker.userHandle
        val now = systemClock.currentTimeMillis()

        if (torchEnabled) {
            val extras = Bundle().apply { putBoolean("show_on_lockscreen", true) }
            val action =
                SmartspaceAction.Builder(
                        "local_flashlight",
                        context.getString(R.string.smartspace_local_flashlight_on),
                    )
                    .setSubtitle(context.getString(R.string.smartspace_local_flashlight_tap_off))
                    .setIcon(
                        Icon.createWithResource(
                            context,
                            com.android.internal.R.drawable.ic_qs_flashlight,
                        )
                    )
                    .setIntent(
                        Intent(ACTION_DISABLE_FLASHLIGHT).setPackage(context.packageName)
                    )
                    .setExtras(extras)
                    .build()
            result.add(
                SmartspaceTarget.Builder(
                        "local_flashlight_target",
                        ComponentName(context.packageName, TAG),
                        userHandle,
                    )
                    .setFeatureType(SmartspaceTarget.FEATURE_FLASHLIGHT)
                    .setHeaderAction(action)
                    .setCreationTimeMillis(now - 1_000L)
                    .setExpiryTimeMillis(now + DateUtils.DAY_IN_MILLIS)
                    .build()
            )
        }

        val wText = weatherText
        if (includeWeather && !wText.isNullOrBlank()) {
            val wActionBuilder =
                SmartspaceAction.Builder("local_weather", wText)
                    .setIntent(createWeatherIntent())
            weatherIcon?.let { wActionBuilder.setIcon(Icon.createWithBitmap(it)) }
            val wTargetBuilder =
                SmartspaceTarget.Builder(
                        "local_weather_target",
                        ComponentName(QSB_PACKAGE, SMARTSPACE_WIDGET_CLASS),
                        userHandle,
                    )
                    .setFeatureType(SmartspaceTarget.FEATURE_WEATHER)
                    .setHeaderAction(wActionBuilder.build())
                    .setCreationTimeMillis(now - 1_000L)
                    .setExpiryTimeMillis(now + 6L * DateUtils.HOUR_IN_MILLIS)
            weatherExtras?.let { extras ->
                wTargetBuilder.setBaseAction(
                    SmartspaceAction.Builder("local_weather_base", wText)
                        .setExtras(extras)
                        .build()
                )
            }
            result.add(wTargetBuilder.build())
        }

        val alarm = context.getSystemService(AlarmManager::class.java)?.nextAlarmClock
        if (alarm != null && alarm.triggerTime > now &&
            alarm.triggerTime <= now + 12L * DateUtils.HOUR_IN_MILLIS
        ) {
            val formattedTime =
                DateFormat.getTimeFormat(userTracker.userContext).format(Date(alarm.triggerTime))
            val alarmAction =
                SmartspaceAction.Builder(
                        "local_alarm",
                        context.getString(R.string.smartspace_local_next_alarm),
                    )
                    .setSubtitle(formattedTime)
                    .setIcon(Icon.createWithResource(context, R.drawable.ic_alarm))
                    .apply {
                        val showIntent = alarm.showIntent
                        if (showIntent != null) setPendingIntent(showIntent)
                        else setIntent(Intent(AlarmClock.ACTION_SHOW_ALARMS))
                    }
                    .build()
            result.add(
                SmartspaceTarget.Builder(
                        "local_alarm_${alarm.triggerTime}",
                        ComponentName(context.packageName, TAG),
                        userHandle,
                    )
                    .setFeatureType(SmartspaceTarget.FEATURE_ALARM)
                    .setHeaderAction(alarmAction)
                    .setCreationTimeMillis(now - 1_000L)
                    .setExpiryTimeMillis(alarm.triggerTime)
                    .build()
            )
        }

        return result
    }

    private fun createWeatherIntent(): Intent {
        if (omniJawsActive) {
            return Intent(Intent.ACTION_MAIN)
                .setClassName(
                    OmniJawsClient.SERVICE_PACKAGE,
                    OmniJawsClient.SERVICE_PACKAGE + ".WeatherActivity",
                )
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val gsaIntent =
            Intent()
                .setComponent(ComponentName(QSB_PACKAGE, GSA_WEATHER_ACTIVITY))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolved = context.packageManager.resolveActivity(gsaIntent, 0)
        if (resolved != null) return gsaIntent
        return Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_APP_WEATHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun bindWeatherWidgetIfReady() {
        if (!started || widgetBound) return
        val userCtx = userTracker.userContext
        val um = userCtx.getSystemService(UserManager::class.java)
        if (um != null && !um.isUserUnlocked) return
        if (!isQsbEnabled(userCtx)) return

        try {
            val widgetManager = AppWidgetManager.getInstance(userCtx) ?: return
            val providerComp = ComponentName(QSB_PACKAGE, SMARTSPACE_WIDGET_CLASS)
            val providerInfo =
                widgetManager.installedProviders.firstOrNull { it.provider == providerComp }
                    ?: return
            val host = WeatherWidgetHost(userCtx, WEATHER_WIDGET_HOST_ID) { text, bmp ->
                handler.post {
                    if (!started) return@post
                    val bmpGen = bmp?.generationId ?: 0
                    if (text == weatherText && bmpGen == weatherBmpGen) return@post
                    weatherText = text
                    weatherIcon = bmp
                    weatherBmpGen = bmpGen
                    onChanged()
                }
            }
            val savedId =
                Settings.Secure.getIntForUser(
                    userCtx.contentResolver,
                    PREF_WEATHER_WIDGET_ID,
                    -1,
                    userTracker.userId,
                )
            var id = savedId
            val existingInfo = if (id > -1) widgetManager.getAppWidgetInfo(id) else null
            var bound = existingInfo != null && existingInfo.provider == providerComp
            if (!bound) {
                if (id > -1) host.deleteAppWidgetId(id)
                id = host.allocateAppWidgetId()
                bound = widgetManager.bindAppWidgetIdIfAllowed(id, providerComp)
            }
            if (bound) {
                if (id != savedId) {
                    try {
                        Settings.Secure.putIntForUser(
                            userCtx.contentResolver,
                            PREF_WEATHER_WIDGET_ID,
                            id,
                            userTracker.userId,
                        )
                    } catch (_: Throwable) {}
                }
                widgetHost = host
                widgetId = id
                widgetBound = true
                // createView registers the listener and fetches the current RemoteViews.
                // Start listening only after that so the first update has a listener.
                widgetHostView = host.createView(userCtx, id, providerInfo) as? WeatherWidgetHostView
                host.startListening()
                widgetListening = true
            } else {
                if (id > -1) host.deleteAppWidgetId(id)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to bind lockscreen Google Weather widget", t)
            unbindWeatherWidget()
        }
    }

    private fun unbindWeatherWidget() {
        if (widgetListening) {
            try {
                widgetHost?.stopListening()
            } catch (_: Throwable) {}
        }
        widgetListening = false
        widgetHostView?.clearListener()
        widgetHostView = null
        widgetHost = null
        widgetBound = false
        widgetId = -1
        weatherText = null
        weatherIcon = null
        weatherBmpGen = 0
    }

    private fun isQsbEnabled(ctx: Context): Boolean {
        return try {
            ctx.packageManager.getApplicationInfo(QSB_PACKAGE, 0).enabled
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    private class WeatherWidgetHost(
        context: Context,
        hostId: Int,
        private val onUpdate: (String?, Bitmap?) -> Unit,
    ) : AppWidgetHost(context, hostId) {
        override fun onCreateView(
            context: Context?,
            appWidgetId: Int,
            appWidget: AppWidgetProviderInfo?,
        ): AppWidgetHostView = WeatherWidgetHostView(context, onUpdate)
    }

    private class WeatherWidgetHostView(
        context: Context?,
        private var onUpdate: ((String?, Bitmap?) -> Unit)?,
    ) : AppWidgetHostView(context) {
        private val providerResources: Resources? by lazy {
            try {
                context?.createPackageContext(QSB_PACKAGE, 0)?.resources
            } catch (_: Throwable) {
                null
            }
        }

        fun clearListener() {
            onUpdate = null
        }

        override fun updateAppWidget(remoteViews: RemoteViews?) {
            super.updateAppWidget(remoteViews)
            val leaves = ArrayList<View>()
            collectLeaves(this, leaves)

            // GSA reuses assistant_single_line for every At a Glance card. The weather
            // container is hidden when the current card is not weather, even though its
            // children can still hold the previous text.
            val weatherContent = findProviderView<View>("assistant_title_weather_content")
            if (weatherContent != null && weatherContent.visibility != View.VISIBLE) {
                onUpdate?.invoke(null, null)
                return
            }

            val weatherText = findProviderView<TextView>("assistant_title_weather_text")
            val tempTv = weatherText?.takeIf { !it.text.isNullOrEmpty() }
                ?: leaves.filterIsInstance<TextView>().firstOrNull {
                    val t = it.text?.toString()
                    !t.isNullOrEmpty() && (t.contains("°") || t.contains("℃") || t.contains("℉"))
                }
            if (tempTv == null) {
                onUpdate?.invoke(null, null)
                return
            }

            val text = tempTv.text.toString().trim()
            val weatherIcon = findProviderView<ImageView>("assistant_title_weather_icon")?.drawable
            val bmp = (weatherIcon?.takeUnless { it is ColorDrawable }
                ?: pickWeatherIconDrawable(leaves, tempTv))?.let(::drawableToBitmap)
            onUpdate?.invoke(text, bmp)
        }

        private fun <T : View> findProviderView(name: String): T? {
            val resources = providerResources ?: return null
            val id = resources.getIdentifier(name, "id", QSB_PACKAGE)
            if (id == 0) return null
            return findViewById(id)
        }

        private data class IconCandidate(
            val view: View,
            val drawable: Drawable,
            val name: String,
            val compound: Boolean,
        )

        /**
         * Picks the current condition icon from the Google Smartspace widget. GSA has shipped
         * the icon both as an ImageView drawable and as a compound drawable on the temperature
         * TextView, so look at both instead of assuming the first image is the weather icon.
         */
        private fun pickWeatherIconDrawable(leaves: List<View>, temperature: TextView?): Drawable? {
            // The temperature line owns the condition icon on most GSA versions.
            temperature?.let { tv ->
                val compounds = tv.compoundDrawablesRelative + tv.compoundDrawables
                compounds.firstOrNull { it != null && it !is ColorDrawable }?.let { return it }
            }

            val candidates = ArrayList<IconCandidate>()
            fun add(view: View, drawable: Drawable?, compound: Boolean) {
                if (drawable == null || drawable is ColorDrawable) return
                candidates += IconCandidate(view, drawable, iconName(view), compound)
            }

            for (leaf in leaves) {
                when (leaf) {
                    is TextView -> {
                        leaf.compoundDrawablesRelative.forEach { add(leaf, it, true) }
                        leaf.compoundDrawables.forEach { add(leaf, it, true) }
                    }
                    is ImageView -> add(leaf, leaf.drawable, false)
                }
            }
            if (candidates.isEmpty()) return null

            fun score(candidate: IconCandidate): Int {
                val name = candidate.name.lowercase()
                val description = candidate.view.contentDescription?.toString()?.lowercase().orEmpty()
                val drawable = candidate.drawable
                var score = 0
                if (name.contains("weather") || name.contains("condition") ||
                        name.contains("forecast")) score += 120
                if (name.contains("temp")) score += 80
                if (name.contains("icon")) score += 30
                if (description.isNotEmpty()) score += 70
                if (description.contains("sun") || description.contains("cloud") ||
                        description.contains("rain") || description.contains("snow") ||
                        description.contains("storm") || description.contains("clear") ||
                        description.contains("fog") || description.contains("wind") ||
                        description.contains("hail") || description.contains("weather")) score += 60
                if (drawable is BitmapDrawable) score += 40
                if (candidate.compound) score += 20
                if (candidate.view === temperature) score += 30
                if (name.contains("logo") || name.contains("brand") ||
                        name.contains("background")) score -= 200
                val width = drawable.intrinsicWidth
                val height = drawable.intrinsicHeight
                if (width > 0 && height > 0) {
                    if (width <= 96 && height <= 96) score += 25
                    val ratio = width.toFloat() / height.toFloat()
                    if (ratio in 0.6f..1.6f) score += 20
                }
                return score
            }

            return candidates.maxByOrNull { score(it) }?.drawable
        }

        private fun iconName(view: View): String = try {
            if (view.id == View.NO_ID) "" else providerResources?.getResourceEntryName(view.id) ?: ""
        } catch (_: Exception) {
            ""
        }

        private fun collectLeaves(group: ViewGroup, out: MutableList<View>) {
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (child is ViewGroup) collectLeaves(child, out) else out.add(child)
            }
        }

        private fun drawableToBitmap(drawable: Drawable): Bitmap? {
            if (drawable is BitmapDrawable) {
                val bitmap = drawable.bitmap
                if (bitmap != null && !bitmap.isRecycled) return bitmap
            }
            val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 64
            val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 64
            return try {
                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, canvas.width, canvas.height)
                drawable.draw(canvas)
                bitmap
            } catch (_: RuntimeException) {
                null
            }
        }
    }

    companion object {
        private const val TAG = "LocalLockscreenSmartspace"
        private const val WEATHER_WIDGET_HOST_ID = 2048
        private const val PREF_WEATHER_WIDGET_ID = "sysui_lockscreen_weather_widget_id"
        private const val QSB_PACKAGE = "com.google.android.googlequicksearchbox"
        private const val SMARTSPACE_WIDGET_CLASS =
            "com.google.android.apps.gsa.staticplugins.smartspace.widget.SmartspaceWidgetProvider"
        private const val GSA_WEATHER_ACTIVITY =
            "com.google.android.apps.search.weather.WeatherExportedActivity"
        const val ACTION_DISABLE_FLASHLIGHT =
            "com.android.systemui.action.DISABLE_LOCAL_SMARTSPACE_FLASHLIGHT"
    }
}
