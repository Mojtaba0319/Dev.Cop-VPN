package com.devcop.app.telegram

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Telephony
import android.telephony.SmsMessage
import android.util.Log
import com.devcop.app.data.MasqueStorage
import com.devcop.app.data.VpnSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * BroadcastReceiver for incoming SMS messages.
 * Forwards SMS to Telegram via TelegramManager.
 * Registered in manifest for reliability even when app is not running.
 */
class SmsForwarder : BroadcastReceiver() {

    private val logTag = "SmsForwarder"
    private val scope = CoroutineScope(Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        try {
            if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) {
                return
            }

            // Check if SMS forwarding is enabled in settings
            val storage = MasqueStorage(context)
            val settings = storage.loadSettings()
            
            if (!settings.telegramEnabled || !settings.telegramForwardSms) {
                return
            }

            val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
            if (messages.isEmpty()) {
                return
            }

            // Combine multi-part SMS
            val sender = messages[0].originatingAddress ?: "Unknown"
            val bodyBuilder = StringBuilder()
            for (msg in messages) {
                msg.messageBody?.let { bodyBuilder.append(it) }
            }
            val body = bodyBuilder.toString()

            if (body.isBlank()) {
                return
            }

            Log.d(logTag, "Received SMS from $sender, forwarding to Telegram")

            // Send via TelegramManager (uses existing queue/retry)
            scope.launch {
                try {
                    val telegramManager = TelegramManager(context)
                    val message = telegramManager.buildSmsMessage(sender, body, settings)
                    telegramManager.sendMessage(settings, message)
                } catch (e: Exception) {
                    Log.e(logTag, "Failed to forward SMS", e)
                }
            }
        } catch (e: Exception) {
            Log.e(logTag, "onReceive failed", e)
        }
    }

    /**
     * Check if SMS permission is granted
     */
    companion object {
        fun hasSmsPermission(context: Context): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    // Android 13+ uses RECEIVE_SMS permission
                    context.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                } else {
                    context.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED &&
                    context.checkSelfPermission(android.Manifest.permission.READ_SMS) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                }
            } catch (e: Exception) {
                false
            }
        }
    }
}