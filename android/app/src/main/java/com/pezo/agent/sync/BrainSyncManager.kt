package com.pezo.agent.sync

import android.content.Context
import android.util.Base64
import com.pezo.agent.api.PezoApiClient
import java.io.File

data class BrainSyncReport(
    val brainBytes: Int,
    val sha256Prefix: String,
    val syncDir: String,
)

/**
 * Pulls a consistent WAL-checkpointed snapshot of `pezo_brain.db` and `state.json`
 * from `pezo-core` (`GET /sync/bundle`) and writes it atomically to private app storage.
 */
class BrainSyncManager(
    private val context: Context,
    private val api: PezoApiClient,
) {
    suspend fun snapshotFromCore(): BrainSyncReport {
        val bundle = api.exportSyncBundle()
        val syncDir = File(context.filesDir, "pezo_sync").apply { mkdirs() }

        val stateTmp = File(syncDir, "state.json.tmp")
        val stateFile = File(syncDir, "state.json")
        stateTmp.writeText(bundle.stateJson, Charsets.UTF_8)
        stateTmp.renameTo(stateFile)

        if (bundle.brainDbBase64.isNotBlank()) {
            val bytes = Base64.decode(bundle.brainDbBase64, Base64.DEFAULT)
            val dbTmp = File(syncDir, "pezo_brain.db.tmp")
            val dbFile = File(syncDir, "pezo_brain.db")
            dbTmp.writeBytes(bytes)
            dbTmp.renameTo(dbFile)
        }

        return BrainSyncReport(
            brainBytes = bundle.brainBytes,
            sha256Prefix = bundle.brainSha256.take(12),
            syncDir = syncDir.absolutePath,
        )
    }
}
