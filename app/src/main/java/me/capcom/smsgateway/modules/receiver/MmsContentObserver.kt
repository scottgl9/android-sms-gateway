package me.capcom.smsgateway.modules.receiver

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import me.capcom.smsgateway.modules.logs.LogsService
import me.capcom.smsgateway.modules.logs.db.LogEntry
import me.capcom.smsgateway.modules.receiver.data.InboxMessage
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class MmsContentObserver : KoinComponent {
    private val context: Context by inject()
    private val storage: StateStorage by inject()
    private val receiverSvc: ReceiverService by inject()
    private val logsService: LogsService by inject()

    private var handlerThread: HandlerThread? = null
    private var observer: ContentObserver? = null

    private val startupBackfillWindow = 5L

    fun start() {
        if (observer != null) {
            logsService.insert(
                LogEntry.Priority.DEBUG,
                MODULE_NAME,
                "MmsContentObserver already running"
            )
            return
        }

        val currentMaxId = queryMaxMmsId()
        val previousMark = storage.mmsLastProcessedID
        val startupMark = maxOf(0L, currentMaxId - startupBackfillWindow)

        // Always backfill a small recent window on startup instead of trusting
        // the saved high-water mark completely. This recovers MMS that landed
        // while the app/service was starting, restarting, or briefly down.
        storage.mmsLastProcessedID = minOf(previousMark, startupMark)

        logsService.insert(
            LogEntry.Priority.DEBUG,
            MODULE_NAME,
            "Starting MmsContentObserver",
            mapOf(
                "storedHighWaterMark" to storage.mmsLastProcessedID,
                "previousHighWaterMark" to previousMark,
                "startupHighWaterMark" to startupMark,
                "currentMaxMmsId" to currentMaxId,
                "startupBackfillWindow" to startupBackfillWindow,
            )
        )

        val thread = HandlerThread("MmsContentObserver").apply { start() }
        handlerThread = thread

        val obs = object : ContentObserver(Handler(thread.looper)) {
            override fun onChange(selfChange: Boolean) {
                super.onChange(selfChange)
                logsService.insert(
                    LogEntry.Priority.DEBUG,
                    MODULE_NAME,
                    "MmsContentObserver detected content change",
                    mapOf("selfChange" to selfChange)
                )
                processNewMessages()
            }
        }
        observer = obs

        context.contentResolver.registerContentObserver(
            Uri.parse("content://mms"),
            true,
            obs
        )

        processNewMessages()
    }

    fun stop() {
        observer?.let { context.contentResolver.unregisterContentObserver(it) }
        observer = null
        handlerThread?.quitSafely()
        handlerThread = null
        logsService.insert(
            LogEntry.Priority.DEBUG,
            MODULE_NAME,
            "Stopped MmsContentObserver"
        )
    }

    private fun queryMaxMmsId(): Long {
        val cursor = context.contentResolver.query(
            Uri.parse("content://mms"),
            arrayOf("_id"),
            null, null,
            "_id DESC LIMIT 1"
        ) ?: return 0

        return cursor.use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0
        }
    }

    private fun processNewMessages() {
        val mark = storage.mmsLastProcessedID
        // msg_type 132 = retrieve-conf (fully downloaded), msg_box 1 = inbox
        val cursor = context.contentResolver.query(
            Uri.parse("content://mms"),
            arrayOf("_id"),
            "_id > ? AND m_type = 132 AND msg_box = 1",
            arrayOf(mark.toString()),
            "_id ASC"
        ) ?: run {
            logsService.insert(
                LogEntry.Priority.WARN,
                MODULE_NAME,
                "MmsContentObserver query returned null cursor",
                mapOf("highWaterMark" to mark)
            )
            return
        }

        var processed = 0
        cursor.use { c ->
            while (c.moveToNext()) {
                val mmsId = c.getLong(0)
                try {
                    processMmsDownloaded(mmsId)
                    processed++
                } catch (e: Exception) {
                    logsService.insert(
                        LogEntry.Priority.ERROR,
                        MODULE_NAME,
                        "Failed processing downloaded MMS (id=$mmsId)",
                        mapOf(
                            "mmsId" to mmsId,
                            "error" to e.stackTraceToString(),
                        )
                    )
                }
                storage.mmsLastProcessedID = mmsId
            }
        }

        logsService.insert(
            LogEntry.Priority.DEBUG,
            MODULE_NAME,
            "MmsContentObserver scan complete",
            mapOf(
                "startingHighWaterMark" to mark,
                "endingHighWaterMark" to storage.mmsLastProcessedID,
                "processedCount" to processed,
            )
        )
    }

    private fun processMmsDownloaded(mmsId: Long) {
        val message = MmsContentReader.read(context, mmsId)
        if (message == null) {
            logsService.insert(
                LogEntry.Priority.WARN,
                MODULE_NAME,
                "MmsContentReader returned null",
                mapOf("mmsId" to mmsId)
            )
            return
        }

        logsService.insert(
            LogEntry.Priority.DEBUG,
            MODULE_NAME,
            "Processing downloaded MMS",
            mapOf(
                "mmsId" to mmsId,
                "sender" to message.sender,
                "subject" to message.subject,
                "hasBody" to !message.body.isNullOrBlank(),
                "attachmentsCount" to message.attachments.size,
                "date" to message.date,
            )
        )

        receiverSvc.process(
            context,
            InboxMessage.MMS(
                mmsId.toString(),
                message.body,
                message.subject,
                message.attachments.map {
                    InboxMessage.MMS.Attachment(
                        it.partId,
                        it.contentType,
                        it.name,
                        it.size,
                        it.data
                    )
                },
                message.sender,
                message.date,
                message.subscriptionId
            ),
            true,
        )
    }

    companion object {
        private const val TAG = "MmsContentObserver"
    }
}
