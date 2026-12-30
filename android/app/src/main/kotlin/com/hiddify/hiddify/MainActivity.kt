package com.hiddify.hiddify

import android.annotation.SuppressLint
import android.content.Intent
import android.Manifest
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.Base64
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.lifecycleScope
import com.hiddify.hiddify.bg.BoxService
import com.hiddify.hiddify.bg.ServiceConnection
import com.hiddify.hiddify.bg.ServiceNotification
import com.hiddify.hiddify.constant.Alert
import com.hiddify.hiddify.constant.ServiceMode
import com.hiddify.hiddify.constant.Status
import com.hiddify.hiddify.widget.HomeWidget
import com.hiddify.hiddify.widget.HomeWidgetHandler
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.LinkedList
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec


class MainActivity : FlutterFragmentActivity(), ServiceConnection.Callback {
    companion object {
        private const val TAG = "ANDROID/MyActivity"
        lateinit var instance: MainActivity

        /** Whether the app's UI runs: its Dart code then follows the settings (BoxService.move). */
        val uiRunning: Boolean get() = this::instance.isInitialized && !instance.isDestroyed
    }

    private val connection = ServiceConnection(this, this)

    val logList = LinkedList<String>()
    var logCallback: ((Boolean) -> Unit)? = null
    val serviceStatus = MutableLiveData(Status.Stopped)
    val serviceAlerts = MutableLiveData<ServiceEvent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        // a widget link that changes a setting must come from the widget, not from another app,
        // and acts once: an activity made again from its saved state gets its old intent back
        HomeWidget.guardLink(this, intent, replayed = savedInstanceState != null)
        Application.initialize(this)
        super.onCreate(savedInstanceState)
        // Android 15 draws apps targeting SDK 35 edge-to-edge; this does the same on older
        // versions, with transparent bars the Flutter UI draws behind. After super, which
        // tints the status bar for its own fullscreen look.
        enableEdgeToEdge()
    }

    override fun onNewIntent(intent: Intent) {
        // before Flutter's plugins (app links) read it
        HomeWidget.guardLink(this, intent)
        super.onNewIntent(intent)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        instance = this
        reconnect()
        flutterEngine.plugins.add(MethodHandler(lifecycleScope))
        flutterEngine.plugins.add(PlatformSettingsHandler())
        flutterEngine.plugins.add(EventHandler())
        flutterEngine.plugins.add(LogHandler())
        flutterEngine.plugins.add(HomeWidgetHandler(this))
        flutterEngine.plugins.add(OpenedFilesHandler())
        // ZEUS keeps its bearer token and installation ID encrypted with an Android Keystore key.
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "com.zeus.app/secure_storage")
            .setMethodCallHandler { call, result ->
                try {
                    when (call.method) {
                        "read" -> result.success(readZeusSecret())
                        "write" -> {
                            val value = call.argument<String>("value")
                                ?: throw IllegalArgumentException("Missing secure value")
                            writeZeusSecret(value)
                            result.success(null)
                        }
                        "clear" -> {
                            getSharedPreferences("zeus_secure_store", MODE_PRIVATE).edit().clear().apply()
                            result.success(null)
                        }
                        else -> result.notImplemented()
                    }
                } catch (error: Exception) {
                    Log.e(TAG, "ZEUS secure storage operation failed", error)
                    result.error("ZEUS_SECURE_STORAGE", error.message, null)
                }
            }
    }

    private fun zeusSecretKey(): SecretKey {
        val alias = "zeus_session_aes_key"
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private fun writeZeusSecret(value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, zeusSecretKey())
        val encrypted = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        getSharedPreferences("zeus_secure_store", MODE_PRIVATE).edit()
            .putString("session_blob", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .apply()
    }

    private fun readZeusSecret(): String? {
        val encoded = getSharedPreferences("zeus_secure_store", MODE_PRIVATE)
            .getString("session_blob", null) ?: return null
        val encrypted = Base64.decode(encoded, Base64.NO_WRAP)
        if (encrypted.size <= 12) throw IllegalStateException("Stored ZEUS session is corrupted")
        val iv = encrypted.copyOfRange(0, 12)
        val payload = encrypted.copyOfRange(12, encrypted.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, zeusSecretKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(payload).toString(Charsets.UTF_8)
    }

    fun reconnect() {
        connection.reconnect()
    }

    // The start that is still waiting on a permission dialog. Every path that ends a start
    // completes it exactly once: true once the service is asked to start, false once it
    // cannot start (the reason goes out separately as a service alert). Main thread only.
    private var pendingStart: CompletableDeferred<Boolean>? = null

    /** Returns only after the permission dialogs are answered: true if the service was asked to start. */
    @SuppressLint("NewApi")
    suspend fun startService(): Boolean = withContext(Dispatchers.Main) {
        // A second start while the dialogs are open waits for them instead of opening more.
        pendingStart?.let { return@withContext it.await() }
        val start = CompletableDeferred<Boolean>().also { pendingStart = it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !ServiceNotification.checkPermission()) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startService0()
        }
        start.await()
    }

    private fun finishStart(started: Boolean) {
        pendingStart?.complete(started)
        pendingStart = null
    }

    private fun startService0() {
        lifecycleScope.launch(Dispatchers.IO) {
            if (Settings.rebuildServiceMode()) {
                connection.reconnect()
            }
            if (Settings.serviceMode == ServiceMode.VPN) {
                if (prepare()) {
                    return@launch
                }
            }
            // the app starts the core itself, over gRPC, once the service is up
            val intent = Intent(Application.application, Settings.serviceClass())
                .putExtra(BoxService.EXTRA_START_CORE, false)
            withContext(Dispatchers.Main) {
                val started = runCatching { ContextCompat.startForegroundService(this@MainActivity, intent) }
                    .onFailure { onServiceAlert(Alert.StartService, it.message) }
                    .isSuccess
                if (started) Settings.startedByUser = true
                finishStart(started)
            }
        }
    }

    /** True when the start cannot go on now: the VPN dialog is open, or preparing failed. */
    private suspend fun prepare() = withContext(Dispatchers.Main) {
        try {
            val intent = VpnService.prepare(this@MainActivity)
            if (intent != null) {
                prepareLauncher.launch(intent)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            onServiceAlert(Alert.RequestVPNPermission, e.message)
            finishStart(false)
            true
        }
    }
    // The notification permission is asked for, never required: a VPN foreground service runs
    // without it (Android then lists it only in the task manager). Failing the start on a "no"
    // locked the user out for good, since after two refusals Android answers "no" at once
    // without showing the dialog, and the error dialog had no way to grant it.
    private val notificationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { startService0() }

    private val prepareLauncher =
        registerForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            if (result.resultCode == RESULT_OK) {
                startService0()
            } else {
                onServiceAlert(Alert.RequestVPNPermission, null)
                finishStart(false)
            }
        }

    override fun onServiceStatusChanged(status: Status) {
        serviceStatus.postValue(status)
    }

    override fun onServiceAlert(type: Alert, message: String?) {
        serviceAlerts.postValue(ServiceEvent(Status.Stopped, type, message))
    }

    override fun onDestroy() {
        connection.disconnect()
        super.onDestroy()
    }

    /**
     * The app picked in a share sheet opens in its own task. Without this the system starts it
     * in Hiddify's task, on top of this activity: after sharing a log to Telegram, the Hiddify
     * icon and its recents card brought back Telegram's share screen instead of Hiddify.
     * share_plus starts the sheet from here and has no option for it, so the flag is added to
     * the intent inside every chooser this activity starts (startActivity comes through here).
     */
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        if (intent.action == Intent.ACTION_CHOOSER) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)?.let { target ->
                target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                intent.putExtra(Intent.EXTRA_INTENT, target)
            }
        }
        super.startActivityForResult(intent, requestCode, options)
    }
}
