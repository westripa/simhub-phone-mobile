package local.simhub.phone

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import androidx.core.content.IntentCompat
import androidx.core.view.WindowCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import local.simhub.phone.audio.IncomingRingController
import local.simhub.phone.audio.SoundSettings
import local.simhub.phone.audio.SoundSettingsStore
import local.simhub.phone.update.AppUpdateHelper
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

class MainActivity : FlutterActivity() {
    companion object {
        private const val REQ_PERMISSIONS = 1001
        private const val REQ_MICROPHONE = 1002
        private const val REQ_SCAN_QR = 2001
        private const val REQ_SCAN_QR_BATCH = 2002
        private const val REQ_PICK_RINGTONE = 2003
        private const val REQ_PICK_AUDIO = 2004
    }

    private var pendingScanResult: MethodChannel.Result? = null
    private var pendingScanBatch: Boolean = false
    private var pendingPickerResult: MethodChannel.Result? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        PhoneRuntime.context = applicationContext
        PhoneRuntime.activeActivity = WeakReference(this)
        if (intent?.getBooleanExtra(AppUpdateHelper.EXTRA_OPEN_UPDATE_SHEET, false) == true) {
            intent?.removeExtra(AppUpdateHelper.EXTRA_OPEN_UPDATE_SHEET)
            PhoneRuntime.pendingOpenUpdateSheet = true
        }
        syncLockScreenMode(
            forceForIncoming = intent?.getBooleanExtra(PhoneCallService.EXTRA_FROM_INCOMING_CALL, false) == true,
        )

        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            if (missing.contains(Manifest.permission.RECORD_AUDIO)) {
                getSharedPreferences("simhub_phone", MODE_PRIVATE)
                    .edit()
                    .putBoolean("mic_permission_requested", true)
                    .apply()
            }
            requestPermissions(missing.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(AppUpdateHelper.EXTRA_OPEN_UPDATE_SHEET, false)) {
            intent.removeExtra(AppUpdateHelper.EXTRA_OPEN_UPDATE_SHEET)
            PhoneRuntime.pendingOpenUpdateSheet = true
            PhoneRuntime.bridge?.notifyOpenUpdateSheet()
        }
        syncLockScreenMode(
            forceForIncoming = intent.getBooleanExtra(PhoneCallService.EXTRA_FROM_INCOMING_CALL, false),
        )
    }

    override fun onPause() {
        local.simhub.phone.mobile.DeviceAccess.foreground(false)
        super.onPause()
    }

    override fun onResume() {
        local.simhub.phone.mobile.DeviceAccess.foreground(true)
        super.onResume()
        PhoneRuntime.activeActivity = WeakReference(this)
        syncLockScreenMode()
        PhoneRuntime.core?.keepAliveOrRefresh(forceRegister = true)
    }

    fun syncLockScreenMode(forceForIncoming: Boolean = false) {
        runOnUiThread {
            val enable = forceForIncoming || PhoneRuntime.hasLiveCall()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(enable)
                setTurnScreenOn(enable)
            } else {
                @Suppress("DEPRECATION")
                if (enable) {
                    window.addFlags(
                        WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
                    )
                } else {
                    window.clearFlags(
                        WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
                    )
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN,
                KeyEvent.KEYCODE_VOLUME_UP,
                KeyEvent.KEYCODE_MUTE,
                -> {
                    if (IncomingRingController.handleVolumeKeyDown(applicationContext)) {
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        PhoneRuntime.bridge = PhoneCoreBridge(
            engine = flutterEngine,
            onScanQrRequested = { batch, result ->
                launchQrScanner(batch, result)
            },
            onPickSystemRingtone = { result ->
                launchSystemRingtonePicker(result)
            },
            onPickCustomRingtone = { result ->
                launchCustomAudioPicker(result)
            },
            onRequestMicrophone = {
                requestMicrophonePermission()
            },
        )
    }

    private fun requestMicrophonePermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val prefs = getSharedPreferences("simhub_phone", MODE_PRIVATE)
        val alreadyRequested = prefs.getBoolean("mic_permission_requested", false)
        if (!alreadyRequested || shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            prefs.edit().putBoolean("mic_permission_requested", true).apply()
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MICROPHONE)
            return
        }
        BackgroundReadinessHelper.openSetting(applicationContext, "app_details")
    }

    private fun launchSystemRingtonePicker(result: MethodChannel.Result) {
        if (pendingPickerResult != null) {
            result.success(null)
            return
        }
        val settings = SoundSettingsStore.load(applicationContext)
        val existingUri: Uri? = when (settings.ringtoneMode) {
            SoundSettings.MODE_SILENT -> null
            SoundSettings.MODE_SYSTEM_URI -> settings.ringtoneUri.takeIf { it.isNotBlank() }?.let {
                runCatching { Uri.parse(it) }.getOrNull()
            }
            else -> Settings.System.DEFAULT_RINGTONE_URI
        }
        val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
            putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "选择来电铃声")
            putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, existingUri)
        }
        pendingPickerResult = result
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_RINGTONE)
        } catch (_: ActivityNotFoundException) {
            pendingPickerResult = null
            result.error("PICKER_UNAVAILABLE", "当前设备不支持系统铃声选择器", null)
        } catch (err: Exception) {
            pendingPickerResult = null
            result.error("PICKER_ERROR", err.message ?: "无法打开系统铃声选择器", null)
        }
    }

    private fun launchCustomAudioPicker(result: MethodChannel.Result) {
        if (pendingPickerResult != null) {
            result.success(null)
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "audio/*",
                    "audio/mpeg",
                    "audio/mp4",
                    "audio/aac",
                    "audio/flac",
                    "audio/wav",
                    "audio/x-wav",
                    "audio/ogg",
                    "application/ogg",
                ),
            )
        }
        pendingPickerResult = result
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_AUDIO)
        } catch (_: ActivityNotFoundException) {
            pendingPickerResult = null
            result.error("PICKER_UNAVAILABLE", "当前设备不支持文件选择器", null)
        } catch (err: Exception) {
            pendingPickerResult = null
            result.error("PICKER_ERROR", err.message ?: "无法打开音频文件选择器", null)
        }
    }

    private fun launchQrScanner(batch: Boolean, result: MethodChannel.Result) {
        if (pendingScanResult != null) {
            result.success(if (batch) emptyList<String>() else null)
            return
        }
        pendingScanResult = result
        pendingScanBatch = batch
        try {
            val intent = Intent(this, QrScanActivity::class.java)
                .putExtra(QrScanActivity.EXTRA_BATCH_MODE, batch)
            @Suppress("DEPRECATION")
            startActivityForResult(intent, if (batch) REQ_SCAN_QR_BATCH else REQ_SCAN_QR)
        } catch (_: Exception) {
            pendingScanResult = null
            pendingScanBatch = false
            result.success(if (batch) emptyList<String>() else null)
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_SCAN_QR) {
            val result = pendingScanResult
            pendingScanResult = null
            pendingScanBatch = false
            val scanned = if (resultCode == Activity.RESULT_OK) {
                data?.getStringExtra("SCAN_RESULT")?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            result?.success(scanned)
            return
        }
        if (requestCode == REQ_SCAN_QR_BATCH) {
            val result = pendingScanResult
            pendingScanResult = null
            pendingScanBatch = false
            val scannedList = if (resultCode == Activity.RESULT_OK) {
                data?.getStringArrayListExtra(QrScanActivity.EXTRA_SCAN_RESULTS)
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?: emptyList()
            } else {
                emptyList()
            }
            result?.success(scannedList)
            return
        }
        if (requestCode == REQ_PICK_RINGTONE) {
            val result = pendingPickerResult
            pendingPickerResult = null
            if (resultCode != Activity.RESULT_OK || data == null) {
                result?.success(null)
                return
            }
            val pickedUri = IntentCompat.getParcelableExtra(
                data,
                RingtoneManager.EXTRA_RINGTONE_PICKED_URI,
                Uri::class.java,
            )
            if (pickedUri == null) {
                result?.success(
                    mapOf(
                        "mode" to SoundSettings.MODE_SILENT,
                        "uri" to "",
                        "title" to "静音",
                    ),
                )
                return
            }
            if (pickedUri == Settings.System.DEFAULT_RINGTONE_URI) {
                val actualUri = RingtoneManager.getActualDefaultRingtoneUri(
                    applicationContext,
                    RingtoneManager.TYPE_RINGTONE,
                ) ?: pickedUri
                val title = SoundSettingsStore.resolveRingtoneTitle(
                    applicationContext,
                    actualUri,
                    fallback = "系统默认铃声",
                )
                result?.success(
                    mapOf(
                        "mode" to SoundSettings.MODE_SYSTEM_DEFAULT,
                        "uri" to "",
                        "title" to title,
                    ),
                )
                return
            }
            runCatching {
                contentResolver.takePersistableUriPermission(
                    pickedUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            val title = SoundSettingsStore.resolveRingtoneTitle(
                applicationContext,
                pickedUri,
                fallback = "系统铃声",
            )
            result?.success(
                mapOf(
                    "mode" to SoundSettings.MODE_SYSTEM_URI,
                    "uri" to pickedUri.toString(),
                    "title" to title,
                ),
            )
            return
        }
        if (requestCode == REQ_PICK_AUDIO) {
            val result = pendingPickerResult
            pendingPickerResult = null
            val uri = if (resultCode == Activity.RESULT_OK) data?.data else null
            if (uri == null) {
                result?.success(null)
                return
            }
            ioExecutor.execute {
                try {
                    val imported = SoundSettingsStore.importCustomAudio(applicationContext, uri)
                    runOnUiThread { result?.success(imported) }
                } catch (err: Exception) {
                    runOnUiThread {
                        result?.error("INVALID_AUDIO", err.message ?: "导入音频失败", null)
                    }
                }
            }
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onDestroy() {
        if (PhoneRuntime.activeActivity?.get() === this) {
            PhoneRuntime.activeActivity = null
        }
        pendingScanResult?.success(if (pendingScanBatch) emptyList<String>() else null)
        pendingScanResult = null
        pendingScanBatch = false
        pendingPickerResult?.success(null)
        pendingPickerResult = null
        ioExecutor.shutdown()
        if (isFinishing && PhoneRuntime.bridge != null) {
            PhoneRuntime.bridge = null
        }
        super.onDestroy()
    }
}
