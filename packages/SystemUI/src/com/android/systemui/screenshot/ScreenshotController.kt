/*
 * Copyright (C) 2024 The Android Open Source Project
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
package com.android.systemui.screenshot

import android.animation.Animator
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Insets
import android.graphics.Rect
import android.net.Uri
import android.os.PersistableBundle
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.ScrollCaptureResponse
import android.view.ViewRootImpl.ActivityConfigCallback
import android.view.WindowManager.TAKE_SCREENSHOT_PROVIDED_IMAGE
import android.widget.Toast
import android.window.WindowContext
import androidx.core.content.FileProvider
import androidx.core.animation.doOnEnd
import com.android.internal.logging.UiEventLogger
import com.android.settingslib.applications.InterestingConfigChanges
import com.android.systemui.broadcast.BroadcastDispatcher
import com.android.systemui.broadcast.BroadcastSender
import com.android.systemui.clipboardoverlay.ClipboardListener
import com.android.systemui.clipboardoverlay.ClipboardOverlayController
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.res.R
import com.android.systemui.screenshot.ScreenshotShelfViewProxy.ScreenshotViewCallback
import com.android.systemui.screenshot.scroll.ScrollCaptureController.LongScreenshot
import com.android.systemui.screenshot.scroll.ScrollCaptureExecutor
import com.android.systemui.screenshot.ui.viewmodel.ActionButtonAppearance
import com.android.systemui.util.Assert
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.function.Consumer
import kotlin.math.abs

/** Controls the state and flow for screenshots. */
class ScreenshotController
@AssistedInject
internal constructor(
    appContext: Context,
    screenshotWindowFactory: ScreenshotWindow.Factory,
    viewProxyFactory: ScreenshotShelfViewProxy.Factory,
    screenshotNotificationsControllerFactory: ScreenshotNotificationsController.Factory,
    screenshotActionsControllerFactory: ScreenshotActionsController.Factory,
    actionExecutorFactory: ActionExecutor.Factory,
    private val screenshotSoundController: ScreenshotSoundController,
    private val uiEventLogger: UiEventLogger,
    private val imageExporter: ImageExporter,
    private val imageCapture: ImageCapture,
    private val scrollCaptureExecutor: ScrollCaptureExecutor,
    private val screenshotHandler: TimeoutHandler,
    private val broadcastSender: BroadcastSender,
    private val broadcastDispatcher: BroadcastDispatcher,
    private val packageManager: PackageManager,
    private val userManager: UserManager,
    private val assistContentRequester: AssistContentRequester,
    private val messageContainerController: MessageContainerController,
    private val announcementResolver: AnnouncementResolver,
    @Main private val mainExecutor: Executor,
    private val actionIntentCreator: ActionIntentCreator,
    @Assisted private val display: Display,
) : InteractiveScreenshotHandler {
    private val context: WindowContext
    private val viewProxy: ScreenshotShelfViewProxy
    private val notificationController =
        screenshotNotificationsControllerFactory.create(display.displayId)
    private val bgExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val actionsController: ScreenshotActionsController
    private val window: ScreenshotWindow
    private val actionExecutor: ActionExecutor
    private val copyBroadcastReceiver: BroadcastReceiver
    private val currentRequestCallbacks: MutableList<TakeScreenshotService.RequestCallback> =
        mutableListOf()

    private var screenBitmap: Bitmap? = null
    private var screenshotTakenInPortrait = false
    private var screenshotAnimation: Animator? = null
    private var packageName = ""
    private var packageLabel = ""

    /** Tracks config changes that require re-creating UI */
    private val configChanges =
        InterestingConfigChanges(
            ActivityInfo.CONFIG_ORIENTATION or
                ActivityInfo.CONFIG_LAYOUT_DIRECTION or
                ActivityInfo.CONFIG_LOCALE or
                ActivityInfo.CONFIG_UI_MODE or
                ActivityInfo.CONFIG_SCREEN_LAYOUT or
                ActivityInfo.CONFIG_ASSETS_PATHS
        )

    init {
        screenshotHandler.defaultTimeoutMillis = SCREENSHOT_CORNER_DEFAULT_TIMEOUT_MILLIS

        window = screenshotWindowFactory.create(display)
        context = window.getContext()

        viewProxy = viewProxyFactory.getProxy(window, display.displayId)

        screenshotHandler.setOnTimeoutRunnable {
            if (LogConfig.DEBUG_UI) {
                Log.d(TAG, "Corner timeout hit")
            }
            viewProxy.requestDismissal(ScreenshotEvent.SCREENSHOT_INTERACTION_TIMEOUT)
        }

        configChanges.applyNewConfig(appContext.resources)
        reloadAssets()

        actionExecutor = actionExecutorFactory.create(window.window, viewProxy) { finishDismiss() }
        actionsController = screenshotActionsControllerFactory.getController(actionExecutor)

        copyBroadcastReceiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (ClipboardOverlayController.COPY_OVERLAY_ACTION == intent.action) {
                        viewProxy.requestDismissal(ScreenshotEvent.SCREENSHOT_DISMISSED_OTHER)
                    }
                }
            }
        broadcastDispatcher.registerReceiver(
            copyBroadcastReceiver,
            IntentFilter(ClipboardOverlayController.COPY_OVERLAY_ACTION),
            null,
            null,
            Context.RECEIVER_NOT_EXPORTED,
            ClipboardOverlayController.SELF_PERMISSION,
        )
    }

    override fun handleScreenshot(
        screenshot: ScreenshotData,
        finisher: Consumer<Uri?>,
        requestCallback: TakeScreenshotService.RequestCallback,
    ) {
        Assert.isMainThread()
        screenshotHandler.resetTimeout()

        packageLabel = runCatching {
            val info = packageManager.getApplicationInfo(screenshot.packageNameString, 0)
            info.loadLabel(packageManager).toString()
        }.getOrDefault("")
        scrollCaptureExecutor.longScreenshotHolder.foregroundAppName = packageLabel

        val currentBitmap = screenshot.bitmap
        if (currentBitmap == null) {
            Log.e(TAG, "handleScreenshot: Screenshot bitmap was null")
            notificationController.notifyScreenshotError(R.string.screenshot_failed_to_capture_text)
            requestCallback.reportError()
            return
        }

        screenBitmap = currentBitmap
        val oldPackageName = packageName
        packageName = screenshot.packageNameString

        if (!isUserSetupComplete(Process.myUserHandle())) {
            Log.w(TAG, "User setup not complete, displaying toast only")
            // User setup isn't complete, so we don't want to show any UI beyond a toast, as editing
            // and sharing shouldn't be exposed to the user.
            saveScreenshotAndToast(screenshot, finisher)
            requestCallback.onFinish()
            return
        }
        currentRequestCallbacks.add(requestCallback)

        broadcastSender.sendBroadcast(
            Intent(ClipboardOverlayController.SCREENSHOT_ACTION),
            ClipboardOverlayController.SELF_PERMISSION,
        )

        screenshotTakenInPortrait =
            context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

        // Optimizations
        currentBitmap.setHasAlpha(false)
        currentBitmap.prepareToDraw()

        prepareViewForNewScreenshot(screenshot, oldPackageName)
        // A SystemUI FileProvider URI must belong to the same user as the capture.
        val clipboardOnly =
            screenshot.customSaveUri == null &&
                screenshot.type != TAKE_SCREENSHOT_PROVIDED_IMAGE &&
                screenshot.userHandle == Process.myUserHandle() &&
                screenshot.userHandle.identifier == ActivityManager.getCurrentUser() &&
                Settings.System.getIntForUser(
                    context.contentResolver,
                    Settings.System.SCREENSHOT_CLIPBOARD_ONLY,
                    0,
                    screenshot.userHandle.identifier,
                ) == 1
        screenshotHandler.defaultTimeoutMillis =
            if (clipboardOnly) SCREENSHOT_CLIPBOARD_ONLY_TIMEOUT_MILLIS
            else SCREENSHOT_CORNER_DEFAULT_TIMEOUT_MILLIS
        screenshotHandler.resetTimeout()
        val requestId = actionsController.setCurrentScreenshot(
            if (clipboardOnly) screenshot.copy(clipboardOnly = true) else screenshot
        )
        if (clipboardOnly) {
            copyScreenshot(screenshot, requestId, currentBitmap, finisher)
        } else {
            saveScreenshotInBackground(screenshot, requestId, finisher) { result ->
                if (result.uri != null) {
                    val savedScreenshot =
                        ScreenshotSavedResult(result.uri, screenshot.userHandle, result.timestamp)
                    actionsController.setCompletedScreenshot(requestId, savedScreenshot)
                }
            }
        }

        if (screenshot.taskId >= 0) {
            assistContentRequester.requestAssistContent(screenshot.taskId) { assistContent ->
                actionsController.onAssistContent(requestId, assistContent)
            }
        } else {
            actionsController.onAssistContent(requestId, null)
        }

        // The window is focusable by default
        window.setFocusable(true)
        viewProxy.requestFocus()

        if (!screenshot.suppressLongScreenshot) {
            enqueueScrollCaptureRequest(requestId, screenshot.userHandle)
        }

        window.attachWindow()

        var bounds =
            screenshot.originalScreenBounds ?: Rect(0, 0, currentBitmap.width, currentBitmap.height)

        val showFlash: Boolean
        if (screenshot.type == TAKE_SCREENSHOT_PROVIDED_IMAGE) {
            if (
                aspectRatiosMatch(
                    currentBitmap,
                    screenshot.originalInsets,
                    screenshot.originalScreenBounds,
                )
            ) {
                showFlash = false
            } else {
                showFlash = true
                bounds = Rect(0, 0, currentBitmap.width, currentBitmap.height)
            }
        } else {
            showFlash = true
        }

        viewProxy.prepareEntranceAnimation {
            startAnimation(bounds, showFlash) {
                messageContainerController.onScreenshotTaken(screenshot)
            }
        }

        viewProxy.screenshot = screenshot
    }

    private fun prepareViewForNewScreenshot(screenshot: ScreenshotData, oldPackageName: String?) {
        window.whenWindowAttached {
            announcementResolver.getScreenshotAnnouncement(screenshot.userHandle.identifier) {
                viewProxy.setSavingAnnouncement(it)
            }
        }

        viewProxy.reset()

        if (viewProxy.isAttachedToWindow) {
            // if we didn't already dismiss for another reason
            if (!viewProxy.isDismissing) {
                uiEventLogger.log(ScreenshotEvent.SCREENSHOT_REENTERED, 0, oldPackageName)
            }
            if (LogConfig.DEBUG_WINDOW) {
                Log.d(
                    TAG,
                    "saveScreenshot: screenshotView is already attached, resetting. " +
                        "(dismissing=${viewProxy.isDismissing})",
                )
            }
        }

        viewProxy.packageName = packageName
    }

    /**
     * Requests the view to dismiss the current screenshot (may be ignored, if screenshot is already
     * being dismissed)
     */
    override fun requestDismissal(event: ScreenshotEvent) {
        viewProxy.requestDismissal(event)
    }

    override fun isPendingSharedTransition(): Boolean {
        return actionExecutor.isPendingSharedTransition
    }

    // Any cleanup needed when the service is being destroyed.
    override fun onDestroy() {
        removeWindow()
        screenshotSoundController.releaseScreenshotSoundAsync()
        releaseContext()
        bgExecutor.shutdown()
        screenshotHandler.cancelTimeout()
    }

    override fun getDisplay() = display

    /** Release the constructed window context. */
    private fun releaseContext() {
        broadcastDispatcher.unregisterReceiver(copyBroadcastReceiver)
        context.release()
    }

    /** Update resources on configuration change. Reinflate for theme/color changes. */
    private fun reloadAssets() {
        if (LogConfig.DEBUG_UI) {
            Log.d(TAG, "reloadAssets()")
        }

        messageContainerController.setView(viewProxy.view)
        viewProxy.callbacks =
            object : ScreenshotViewCallback {
                override fun onUserInteraction() {
                    if (LogConfig.DEBUG_INPUT) {
                        Log.d(TAG, "onUserInteraction")
                    }
                    screenshotHandler.resetTimeout()
                }

                override fun onDismiss() {
                    finishDismiss()
                }

                override fun onTouchOutside() {
                    viewProxy.requestDismissal(ScreenshotEvent.SCREENSHOT_DISMISSED_OTHER)
                }
            }

        if (LogConfig.DEBUG_WINDOW) {
            Log.d(TAG, "setContentView: " + viewProxy.view)
        }
        window.setContentView(viewProxy.view)
    }

    private fun enqueueScrollCaptureRequest(requestId: UUID, owner: UserHandle) {
        // Wait until this window is attached to request because it is
        // the reference used to locate the target window (below).
        window.whenWindowAttached {
            requestScrollCapture(requestId, owner)
            window.setActivityConfigCallback(
                object : ActivityConfigCallback {
                    override fun onConfigurationChanged(
                        overrideConfig: Configuration,
                        newDisplayId: Int,
                    ) {
                        if (configChanges.applyNewConfig(context.resources)) {
                            // Hide the scroll chip until we know it's available in this
                            // orientation
                            actionsController.onScrollChipInvalidated()
                            // Delay scroll capture eval a bit to allow the underlying activity
                            // to set up in the new orientation.
                            screenshotHandler.postDelayed(
                                { requestScrollCapture(requestId, owner) },
                                150,
                            )
                            viewProxy.updateInsets()
                            // Screenshot animation calculations won't be valid anymore, so just end
                            screenshotAnimation?.let { currentAnimation ->
                                if (currentAnimation.isRunning) {
                                    currentAnimation.end()
                                }
                            }
                        }
                    }
                }
            )
        }
    }

    private fun requestScrollCapture(requestId: UUID, owner: UserHandle) {
        scrollCaptureExecutor.requestScrollCapture(display.displayId, window.getWindowToken()) {
            response: ScrollCaptureResponse ->
            Log.i(TAG, "Scroll capture response: $response")
            uiEventLogger.log(
                ScreenshotEvent.SCREENSHOT_LONG_SCREENSHOT_IMPRESSION,
                0,
                response.packageName,
            )
            actionsController.onScrollChipReady(requestId) { uri ->
                onScrollButtonClicked(owner, response, uri)
            }
        }
    }

    private fun onScrollButtonClicked(
        owner: UserHandle,
        response: ScrollCaptureResponse,
        originalBitmapUri: Uri,
    ) {
        if (LogConfig.DEBUG_INPUT) {
            Log.d(TAG, "scroll chip tapped")
        }
        uiEventLogger.log(
            ScreenshotEvent.SCREENSHOT_LONG_SCREENSHOT_REQUESTED,
            0,
            response.packageName,
        )
        val newScreenshot = imageCapture.captureDisplay(display.displayId, null)
        if (newScreenshot == null) {
            Log.e(TAG, "Failed to capture current screenshot for scroll transition!")
            return
        }
        // delay starting scroll capture to make sure scrim is up before the app moves
        viewProxy.prepareScrollingTransition(response, newScreenshot, screenshotTakenInPortrait) {
            executeBatchScrollCapture(response, owner, originalBitmapUri)
        }
    }

    private fun executeBatchScrollCapture(
        response: ScrollCaptureResponse,
        owner: UserHandle,
        originalBitmapUri: Uri,
    ) {
        scrollCaptureExecutor.executeBatchScrollCapture(
            response,
            {
                val intent =
                    actionIntentCreator.createLongScreenshotIntent(owner, originalBitmapUri)
                val options = ActivityOptions.makeBasic()
                options.setLaunchDisplayId(context.displayId)
                context.startActivity(intent, options.toBundle())
            },
            { viewProxy.restoreNonScrollingUi() },
            { transitionDestination: Rect, onTransitionEnd: Runnable, longScreenshot: LongScreenshot
                ->
                viewProxy.startLongScreenshotTransition(
                    transitionDestination,
                    onTransitionEnd,
                    longScreenshot,
                )
            },
        )
    }

    override fun removeWindow() {
        window.removeWindow()
        viewProxy.stopInputListening()
    }

    /**
     * Save the bitmap but don't show the normal screenshot UI.. just a toast (or notification on
     * failure).
     */
    private fun saveScreenshotAndToast(screenshot: ScreenshotData, finisher: Consumer<Uri?>) {
        // Play the shutter sound to notify that we've taken a screenshot
        screenshotSoundController.playScreenshotSoundAsync()

        saveScreenshotInBackground(screenshot, UUID.randomUUID(), finisher) {
            result: ImageExporter.Result ->
            if (result.uri != null) {
                screenshotHandler.post {
                    Toast.makeText(context, R.string.screenshot_saved_title, Toast.LENGTH_SHORT)
                        .show()
                }
            }
        }
    }

    /** Starts the animation after taking the screenshot */
    private fun startAnimation(
        screenRect: Rect,
        showFlash: Boolean,
        onAnimationComplete: Runnable?,
    ) {
        screenshotAnimation?.let { currentAnimation ->
            if (currentAnimation.isRunning) {
                currentAnimation.cancel()
            }
        }

        screenshotAnimation =
            viewProxy.createScreenshotDropInAnimation(screenRect, showFlash).apply {
                doOnEnd { onAnimationComplete?.run() }
                // Play the shutter sound to notify that we've taken a screenshot
                screenshotSoundController.playScreenshotSoundAsync()
                if (LogConfig.DEBUG_ANIM) {
                    Log.d(TAG, "starting post-screenshot animation")
                }
                start()
            }
    }

    /** Reset screenshot view and then call onCompleteRunnable */
    private fun finishDismiss() {
        Log.d(TAG, "finishDismiss")
        actionsController.endScreenshotSession()
        scrollCaptureExecutor.close()
        currentRequestCallbacks.forEach { it.onFinish() }
        currentRequestCallbacks.clear()
        viewProxy.reset()
        removeWindow()
        screenshotHandler.defaultTimeoutMillis = SCREENSHOT_CORNER_DEFAULT_TIMEOUT_MILLIS
        screenshotHandler.cancelTimeout()
    }

    private fun copyScreenshot(
        screenshot: ScreenshotData,
        requestId: UUID,
        bitmap: Bitmap,
        finisher: Consumer<Uri?>,
    ) {
        val owner = screenshot.userHandle
        val app = context.applicationContext
        val captureLabel = packageLabel
        bgExecutor.execute {
            val directory = File(app.cacheDir, "screenshot")
            val fileName = "$requestId.png"
            val file = File(directory, fileName)
            val timestamp = System.currentTimeMillis()
            val uri = try {
                check(directory.isDirectory || directory.mkdirs())
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                val contentUri =
                    FileProvider.getUriForFile(app, FILEPROVIDER_AUTHORITY, file)
                check(owner.identifier == ActivityManager.getCurrentUser())
                val clip = ClipData.newUri(app.contentResolver, "Screenshot", contentUri)
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipboardListener.EXTRA_SUPPRESS_OVERLAY, true)
                    putString(EXTRA_CLIPBOARD_REQUEST_ID, fileName)
                }
                checkNotNull(app.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                // Sweep expired cache files only after switching the active clip so active pastes stay valid.
                directory.listFiles()?.forEach {
                    if (timestamp - it.lastModified() > CLIPBOARD_CACHE_TTL_MS &&
                        !isActiveClipboardFile(app, it.name)
                    ) {
                        it.delete()
                    }
                }
                android.os.Handler(app.mainLooper).postDelayed(
                    {
                        java.util.concurrent.ForkJoinPool.commonPool().execute {
                            if (!isActiveClipboardFile(app, fileName)) {
                                file.delete()
                            }
                        }
                    },
                    CLIPBOARD_CACHE_TTL_MS,
                )
                contentUri
            } catch (e: Exception) {
                file.delete()
                Log.e(TAG, "Failed to copy screenshot", e)
                null
            }
            mainExecutor.execute {
                if (uri == null) {
                    logScreenshotResultStatus(null, owner)
                } else {
                    Toast.makeText(app, R.string.clipboard_image_copied, Toast.LENGTH_SHORT).show()
                    actionsController.setCompletedScreenshot(
                        requestId, ScreenshotSavedResult(uri, owner, timestamp)
                    )
                    actionsController.offerSave(
                        requestId,
                        ActionButtonAppearance(
                            context.getDrawable(R.drawable.ic_screenshot_save),
                            null,
                            context.getString(R.string.screenshot_save_to_storage_label),
                        ),
                    ) { done ->
                        if (owner.identifier != ActivityManager.getCurrentUser()) {
                            logScreenshotResultStatus(null, owner)
                            done(false)
                        } else {
                            saveScreenshotInBackground(
                                screenshot, requestId, Consumer { saved ->
                                    if (saved != null) {
                                        screenshotHandler.defaultTimeoutMillis =
                                            SCREENSHOT_CORNER_DEFAULT_TIMEOUT_MILLIS
                                        Toast.makeText(app, R.string.screenshot_saved_title,
                                            Toast.LENGTH_SHORT).show()
                                    }
                                    done(saved != null)
                                }, captureLabel,
                            ) { saved ->
                                if (saved.uri != null) {
                                    actionsController.setCompletedScreenshot(
                                        requestId, ScreenshotSavedResult(saved.uri, owner, saved.timestamp)
                                    )
                                }
                            }
                        }
                    }
                }
                finisher.accept(uri)
            }
        }
    }

    private fun saveScreenshotInBackground(
        screenshot: ScreenshotData,
        requestId: UUID,
        finisher: Consumer<Uri?>,
        captureLabel: String = packageLabel,
        onResult: Consumer<ImageExporter.Result>,
    ) {
        val future =
            imageExporter.export(
                bgExecutor,
                requestId,
                screenshot.bitmap,
                screenshot.userHandle,
                display.displayId,
                screenshot.customSaveUri,
                captureLabel,
            )
        future.addListener(
            {
                try {
                    val result = future.get()
                    Log.d(TAG, "Saved screenshot: $result")

                    // Signifies custom save failed & saved to default folder instead
                    if (
                        screenshot.customSaveUri != null &&
                            !result.uri.toString().startsWith(screenshot.customSaveUri.toString())
                    ) {
                        val customFolderName =
                            screenshot.customSaveUri.lastPathSegment
                                ?.split(":")
                                ?.last()
                                ?.split("/")
                                ?.last()
                                ?.let {
                                    if (it.length > 15) {
                                        "${it.take(15)}…"
                                    } else {
                                        it
                                    }
                                }
                        val defaultSaveErrorText =
                            context.getString(
                                R.string.screenshot_custom_uri_save_fail_message,
                                customFolderName,
                            )
                        notificationController.notifyCustomUriSaveError(defaultSaveErrorText)
                    }

                    logScreenshotResultStatus(result.uri, screenshot.userHandle)
                    onResult.accept(result)
                    if (LogConfig.DEBUG_CALLBACK) {
                        Log.d(TAG, "finished bg processing, calling back with uri: ${result.uri}")
                    }
                    finisher.accept(result.uri)
                } catch (e: Exception) {
                    Log.d(TAG, "Failed to store screenshot", e)
                    logScreenshotResultStatus(null, screenshot.userHandle)
                    if (LogConfig.DEBUG_CALLBACK) {
                        Log.d(TAG, "calling back with uri: null")
                    }
                    finisher.accept(null)
                }
            },
            mainExecutor,
        )
    }

    /** Logs success/failure of the screenshot saving task, and shows an error if it failed. */
    private fun logScreenshotResultStatus(uri: Uri?, owner: UserHandle) {
        if (uri == null) {
            uiEventLogger.log(ScreenshotEvent.SCREENSHOT_NOT_SAVED, 0, packageName)
            notificationController.notifyScreenshotError(R.string.screenshot_failed_to_save_text)
        } else {
            uiEventLogger.log(ScreenshotEvent.SCREENSHOT_SAVED, 0, packageName)
            if (userManager.isManagedProfile(owner.identifier)) {
                uiEventLogger.log(ScreenshotEvent.SCREENSHOT_SAVED_TO_WORK_PROFILE, 0, packageName)
            }
        }
    }

    private fun isUserSetupComplete(owner: UserHandle): Boolean {
        return Settings.Secure.getInt(
            context.createContextAsUser(owner, 0).contentResolver,
            SETTINGS_SECURE_USER_SETUP_COMPLETE,
            0,
        ) == 1
    }

    private val fullScreenRect: Rect
        get() {
            val displayMetrics = DisplayMetrics()
            display.getRealMetrics(displayMetrics)
            return Rect(0, 0, displayMetrics.widthPixels, displayMetrics.heightPixels)
        }

    /** Injectable factory to create screenshot controller instances for a specific display. */
    @AssistedFactory
    interface Factory : InteractiveScreenshotHandler.Factory {
        /**
         * Creates an instance of the controller for that specific display.
         *
         * @param display display to capture
         */
        override fun create(display: Display): ScreenshotController
    }

    companion object {
        private val TAG: String = LogConfig.logTag(ScreenshotController::class.java)

        // From WizardManagerHelper.java
        private const val SETTINGS_SECURE_USER_SETUP_COMPLETE = "user_setup_complete"

        const val SCREENSHOT_CORNER_DEFAULT_TIMEOUT_MILLIS: Int = 3000
        private const val SCREENSHOT_CLIPBOARD_ONLY_TIMEOUT_MILLIS: Int = 6000
        const val FILEPROVIDER_AUTHORITY: String = "com.android.systemui.fileprovider"
        const val EXTRA_CLIPBOARD_REQUEST_ID: String =
            "com.android.systemui.screenshot.CLIPBOARD_REQUEST_ID"
        private const val CLIPBOARD_CACHE_TTL_MS: Long = 3_600_000L

        private fun isActiveClipboardFile(context: Context, fileName: String): Boolean {
            return try {
                val cm = context.getSystemService(ClipboardManager::class.java)
                val extras = cm?.primaryClipDescription?.extras
                extras?.getString(EXTRA_CLIPBOARD_REQUEST_ID) == fileName
            } catch (_: Exception) {
                true
            }
        }

        /** Does the aspect ratio of the bitmap with insets removed match the bounds. */
        private fun aspectRatiosMatch(
            bitmap: Bitmap,
            bitmapInsets: Insets,
            screenBounds: Rect?,
        ): Boolean {
            if (screenBounds == null) {
                return false
            }
            val insettedWidth = bitmap.width - bitmapInsets.left - bitmapInsets.right
            val insettedHeight = bitmap.height - bitmapInsets.top - bitmapInsets.bottom

            if (
                insettedHeight == 0 || insettedWidth == 0 || bitmap.width == 0 || bitmap.height == 0
            ) {
                if (LogConfig.DEBUG_UI) {
                    Log.e(
                        TAG,
                        "Provided bitmap and insets create degenerate region: " +
                            "${bitmap.width} x ${bitmap.height} $bitmapInsets",
                    )
                }
                return false
            }

            val insettedBitmapAspect = insettedWidth.toFloat() / insettedHeight
            val boundsAspect = screenBounds.width().toFloat() / screenBounds.height()

            val matchWithinTolerance = abs((insettedBitmapAspect - boundsAspect).toDouble()) < 0.1f
            if (LogConfig.DEBUG_UI) {
                Log.d(
                    TAG,
                    "aspectRatiosMatch: don't match bitmap: " +
                        "$insettedBitmapAspect, bounds: $boundsAspect",
                )
            }
            return matchWithinTolerance
        }
    }
}
