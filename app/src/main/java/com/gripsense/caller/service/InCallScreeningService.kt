package com.gripsense.caller.service

import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.CallScreeningService.CallResponse
import androidx.annotation.RequiresApi
import com.gripsense.caller.extract.ContactEnricher

/**
 * 运营商号码兜底服务（Android 10+，无需设为默认电话应用，只需在系统来电筛选角色中勾选）。
 *
 * 安全红线：本服务只做号码只读缓存，并**立即显式放行**（disallowCall=false），
 * 绝不拦截、绝不静默任何来电，保证系统原生响铃零延迟、零误拦。
 */
@RequiresApi(Build.VERSION_CODES.Q)
class InCallScreeningService : CallScreeningService() {

    override fun onScreenCall(callDetails: Call.Details) {
        try {
            if (callDetails.callDirection == Call.Details.DIRECTION_INCOMING) {
                CallOverlayService.ensureRunning(this)
                val number = callDetails.handle?.schemeSpecificPart
                if (!number.isNullOrBlank()) {
                    ContactEnricher.recordScreeningNumber(number)
                }
            }
        } catch (_: Throwable) {
        } finally {
            // 立即放行，绝不拦截来电
            try {
                respondToCall(
                    callDetails,
                    CallResponse.Builder().setDisallowCall(false).build()
                )
            } catch (_: Throwable) {
            }
        }
    }
}
