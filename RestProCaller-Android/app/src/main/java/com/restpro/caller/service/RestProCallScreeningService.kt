package com.restpro.caller.service

import android.net.Uri
import android.telecom.Call
import android.telecom.CallScreeningService
import com.restpro.caller.RestProCallerApp
import com.restpro.caller.data.local.DeliverySummaryEntity
import com.restpro.caller.data.local.DiagnosticEventEntity
import com.restpro.caller.data.local.PendingCallEntity
import com.restpro.caller.sync.CallSyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * خدمة التقاط أرقام المكالمات الواردة الرسمية من Android.
 *
 * الضمانات الإلزامية:
 * 1. التطبيق لا يصبح تطبيق الهاتف الافتراضي (لا ROLE_DIALER ولا InCallService).
 * 2. لا يرد على المكالمات ولا يرفضها ولا ينهيها ولا يكتمها.
 * 3. يحترم إعداد callsEnabled المرسل من RestPro Desktop.
 * 4. يحفظ المكالمة محليًا أولًا بمعرّف فريد UUID داخل مهلة قصيرة آمنة قبل respondToCall.
 * 5. يسجل أي مشكلة في استخراج الرقم داخل جدول التشخيص لمعرفة السبب الفعلي.
 */
class RestProCallScreeningService : CallScreeningService() {

    override fun onScreenCall(callDetails: Call.Details) {
        val startedAt = System.currentTimeMillis()
        // مرّر المكالمة فورًا للتطبيق الأصلي؛ لا ننتظر قاعدة البيانات أو الشبكة.
        runCatching { respondToCall(callDetails, CallResponse.Builder().build()) }
            .onFailure { android.util.Log.e("RestProCallScreening", "Failed to pass call through", it) }
        try {
            val app = applicationContext as RestProCallerApp
            // أول سجل داخل callback: يثبت أن Android استدعى الخدمة بالفعل.
            recordDiagnostic(app, "INFO", "وصل حدث إلى خدمة مراقبة المكالمات؛ الاتجاه=${callDetails.callDirection}؛ API=${android.os.Build.VERSION.SDK_INT}")

            if (callDetails.callDirection != Call.Details.DIRECTION_INCOMING) {
                recordDiagnostic(app, "INFO", "تم تجاهل الحدث لأنه ليس مكالمة واردة.")
                return
            }

            val pairing = app.keystoreManager.loadPairing()
            if (pairing == null) {
                recordDiagnostic(app, "ERROR", "تم رصد مكالمة واردة لكن لا يوجد اقتران محفوظ بالكمبيوتر.")
                return
            }

            val config = app.keystoreManager.loadDeviceConfig()
            if (!config.callsEnabled) {
                recordDiagnostic(app, "WARN", "تم رصد مكالمة واردة لكن إعداد استقبال المكالمات متوقف في إعدادات الجهاز المحفوظة.")
                return
            }

            val rawNumber = extractPhoneNumber(callDetails)
            if (rawNumber.isBlank()) {
                recordDiagnostic(app, "WARN", "تم رصد مكالمة واردة لكن Android لم يوفّر رقم المتصل (قد يكون مخفيًا أو غير متاح).")
                return
            }

            val callId = UUID.randomUUID().toString()
            val nowMs = System.currentTimeMillis()
            val deviceId = app.keystoreManager.getOrCreateDeviceId()
            val saved = runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(2500L) {
                    val inserted = app.database.callDao().insertPending(
                        PendingCallEntity(
                            callId = callId,
                            phoneNumber = rawNumber,
                            receivedAtEpochMs = nowMs,
                            deviceId = deviceId,
                            serverId = pairing.serverId
                        )
                    )
                    if (inserted != -1L) {
                        app.database.callDao().upsertSummary(
                            DeliverySummaryEntity(
                                callId = callId,
                                maskedOrDisplayNumber = rawNumber,
                                receivedAtEpochMs = nowMs,
                                status = "PENDING",
                                attemptCount = 0
                            )
                        )
                    }
                    inserted != -1L
                }
            }

            if (saved == true) {
                recordDiagnostic(app, "INFO", "نجح التقاط المكالمة وحفظ الرقم محليًا: $rawNumber")
                CallSyncWorker.enqueueImmediate(applicationContext)
            } else {
                recordDiagnostic(app, "ERROR", "تم التقاط الرقم $rawNumber لكن فشل حفظه في طابور الإرسال أو انتهت مهلة قاعدة البيانات.")
            }
        } catch (t: Throwable) {
            android.util.Log.e("RestProCallScreening", "Call screening callback failed", t)
            runCatching {
                val app = applicationContext as RestProCallerApp
                recordDiagnostic(app, "ERROR", "استثناء أثناء معالجة المكالمة: ${t.javaClass.simpleName}: ${t.message ?: "بدون تفاصيل"}")
            }
        } finally {
            android.util.Log.i("RestProCallScreening", "Callback finished in ${System.currentTimeMillis() - startedAt}ms")
        }
    }

    private fun recordDiagnostic(app: RestProCallerApp, level: String, message: String) {
        runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(300L) {
                app.database.callDao().insertDiagnostic(
                    DiagnosticEventEntity(
                        timestampEpochMs = System.currentTimeMillis(),
                        category = "CALL",
                        level = level,
                        message = message
                    )
                )
            }
        }
        val tag = "RestProCallScreening"
        when (level) {
            "ERROR" -> android.util.Log.e(tag, message)
            "WARN" -> android.util.Log.w(tag, message)
            else -> android.util.Log.i(tag, message)
        }
    }

    private fun extractPhoneNumber(callDetails: Call.Details): String {
        val handlePart = callDetails.handle?.schemeSpecificPart?.let { Uri.decode(it) }?.trim().orEmpty()
        if (handlePart.isNotBlank()) return handlePart

        val gatewayPart = callDetails.gatewayInfo?.originalAddress?.schemeSpecificPart
            ?.let { Uri.decode(it) }?.trim().orEmpty()
        if (gatewayPart.isNotBlank()) return gatewayPart

        return ""
    }
}
