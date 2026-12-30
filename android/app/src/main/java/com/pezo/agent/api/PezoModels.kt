package com.pezo.agent.api

data class HealthStatus(
    val ok: Boolean,
    val version: String,
    val nodes: Int,
    val synapses: Int,
    val checkpoints: Int,
    val pendingApprovals: Int,
    val totalMcpCatalog: Int,
    val activeSandboxes: Int,
    val defaultTtsVoice: String,
)

data class McpServerItem(
    val id: String,
    val title: String,
    val description: String,
    val transport: String,
    val category: String,
    val enabled: Boolean,
    val source: String,
)

data class McpCatalogPage(
    val totalCatalog: Int,
    val enabledCount: Int,
    val matched: Int,
    val items: List<McpServerItem>,
)

data class McpToggleResponse(
    val id: String,
    val enabled: Boolean,
    val pid: Int?,
    val activeToolCount: Int,
)

data class TaskResult(
    val taskId: String,
    val goal: String,
    val status: String,
    val summary: String,
    val nextTaskProposal: String?,
    val pendingApprovalId: String?,
    val stepsExecuted: Int,
)

data class PendingApproval(
    val id: String,
    val taskId: String?,
    val toolName: String,
    val riskLevel: String,
    val reason: String,
    val argsJson: String,
)

data class TtsAudioPayload(
    val bytes: ByteArray,
    val contentType: String,
    val provider: String,
    val voice: String,
    val fallbackUsed: Boolean,
)

data class SttTranscript(
    val text: String,
    val provider: String,
    val model: String,
    val fallbackUsed: Boolean,
)

data class SyncBundle(
    val brainBytes: Int,
    val brainSha256: String,
    val brainDbBase64: String,
    val stateJson: String,
)
