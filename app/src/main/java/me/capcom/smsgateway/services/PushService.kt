package me.capcom.smsgateway.services

import android.content.Context
import me.capcom.smsgateway.modules.gateway.workers.RegistrationWorker
import me.capcom.smsgateway.modules.logs.LogsService
import me.capcom.smsgateway.modules.logs.db.LogEntry
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

class PushService {
    companion object : KoinComponent {
        fun register(context: Context) {
            val logger = get<LogsService>()
            logger.insert(
                priority = LogEntry.Priority.INFO,
                module = PushService::class.java.simpleName,
                message = "Firebase push disabled for local debug build"
            )
            RegistrationWorker.start(context, null, false)
        }
    }
}
