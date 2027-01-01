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
    val icon: String = "code",
    val accentColor: String = "#7C6AFF",
    val authBadge: String = "No Auth",
    val logoUrl: String? = null,
    val enabled: Boolean = false,
    val pinned: Boolean = false,
    val source: String = "curated",
    val authKind: String = "",
    val authConfigured: Boolean = false,
    val tokenUrl: String? = null,
    val requiredEnvName: String? = null,
)

data class McpCatalogPage(
    val totalCatalog: Int,
    val enabledCount: Int,
    val matched: Int,
    val categories: List<String>,
    val items: List<McpServerItem>,
)

data class McpToggleResponse(
    val id: String,
    val enabled: Boolean,
    val pid: Int?,
    val activeToolCount: Int,
)

data class ModelPresetItem(
    val id: String,
    val label: String,
    val provider: String,
    val supportsThinking: Boolean,
    val badge: String,
)

data class PulseModelItem(
    val id: String,
    val label: String,
    val provider: String,
    val providerLabel: String,
    val latencyMs: Long,
    val live: Boolean,
    val supportsVision: Boolean,
    val supportsPdf: Boolean,
    val thinkingLevels: List<String>,
    val badge: String,
)

data class PulseScanReport(
    val liveProviders: Int,
    val totalModels: Int,
    val scanMs: Long,
    val recommendedProvider: String?,
    val recommendedModel: String?,
    val models: List<PulseModelItem>,
)

data class ChatAttachmentPayload(
    val kind: String, // "image" | "document" | "file" | "url"
    val name: String,
    val mimeType: String = "",
    val textContent: String? = null,
    val base64Data: String? = null,
    val url: String? = null,
)

data class ChatResponse(
    val sessionId: String,
    val reply: String,
    val thinking: String?,
    val provider: String,
    val model: String,
    val fallbackUsed: Boolean,
    val recalledMemories: Int,
    val activeMcpTools: Int,
    val toolsUsed: List<String> = emptyList(),
    val learnedRule: String? = null,
    val generatedImageB64: String? = null,
    val generatedImageMime: String? = null,
    val uiConfigUpdated: Boolean = false,
    val pendingUiActions: List<UiNavigationActionItem> = emptyList(),
    val consolidation: ConsolidationReportItem? = null,
    val suggestedMode: String? = null,
    val executablePlan: String? = null,
    val pendingStmCount: Int = 0,
    val codeDiffs: List<SelfFileDiffItem> = emptyList(),
    val webSources: List<WebSearchItem> = emptyList(),
    val executionSteps: List<ExecutionStepItem> = emptyList(),
    val contextUsagePercent: Int = 0,
    val estimatedTokens: Int = 0,
)

data class ChatSessionItem(
    val id: String,
    val title: String,
    val mode: String,
    val pinned: Boolean,
    val archived: Boolean,
    val updatedAt: String,
)

data class StoredChatMessageItem(
    val id: String,
    val sessionId: String,
    val role: String,
    val content: String,
    val thinking: String?,
    val modelMeta: String?,
    val attachments: List<String>,
    val toolsUsed: List<String>,
    val createdAt: String,
)

data class MemoryNodeItem(
    val id: String,
    val kind: String,
    val title: String,
    val content: String,
    val tags: List<String>,
    val importance: Double,
    val accessCount: Int,
    val updatedAt: String,
)

data class SynapseItem(
    val id: String,
    val sourceId: String,
    val targetId: String,
    val relation: String,
    val weight: Double,
)

data class NeuralGraphSnapshot(
    val nodes: List<MemoryNodeItem>,
    val synapses: List<SynapseItem>,
    val totalNodes: Int,
    val totalSynapses: Int,
)

data class SelfLearningRuleItem(
    val id: String,
    val title: String,
    val ruleText: String,
    val source: String,
    val confidence: Double,
    val enabled: Boolean,
)

data class SkillItem(
    val id: String,
    val name: String,
    val description: String,
    val instructions: String,
    val category: String,
    val enabled: Boolean,
    val builtin: Boolean,
)

data class ProviderTestResponse(
    val ok: Boolean,
    val provider: String,
    val latencyMs: Long,
    val message: String,
)

data class TaskResult(
    val taskId: String,
    val goal: String,
    val status: String,
    val summary: String,
    val nextTaskProposal: String?,
    val pendingApprovalId: String?,
    val stepsExecuted: Int,
    val stagesCount: Int = 10,
    val deliverablePath: String? = null,
    val learnedLesson: String? = null,
)

data class LoopStatusSnapshot(
    val loopActive: Boolean,
    val stagesTotal: Int,
    val activeLearningRules: Int,
    val enabledSkills: Int,
    val activeMcps: Int,
    val deliverables: List<String>,
    val stageBlueprint: List<String>,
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

data class SelfDevConfigItem(
    val autonomyEnabled: Boolean,
    val allowShellDevCommands: Boolean,
    val githubRepo: String,
    val githubBranchPrefix: String,
    val customInstructions: String,
)

data class SelfEditRecordItem(
    val id: String,
    val timestamp: String,
    val path: String,
    val action: String,
    val summary: String,
)

data class SelfDevStatus(
    val selfSourceDir: String,
    val sourceAvailable: Boolean,
    val indexedFiles: Int,
    val modifiedFiles: List<String>,
    val config: SelfDevConfigItem,
    val recentEdits: List<SelfEditRecordItem>,
    val githubTokenConfigured: Boolean,
)

data class SelfFileDiffItem(
    val path: String,
    val status: String,
    val addedLines: Int,
    val removedLines: Int,
    val diff: String,
)

data class SelfRollbackResult(
    val restoredCount: Int,
    val restoredFiles: List<String>,
)

data class SelfPublishResult(
    val repo: String,
    val branch: String,
    val commitSha: String,
    val prUrl: String,
    val modifiedFiles: List<String>,
    val workflowTriggered: Boolean,
    val workflowNote: String,
)

data class UiConfigItem(
    val themePreset: String = "paper",
    val accentColor: String = "#0D9488",
    val primaryColor: String = "#4F46E5",
    val surfaceColor: String = "#F6F8FB",
    val bgColor: String = "#FFFFFF",
    val fontScale: Float = 1.0f,
    val density: String = "comfortable",
    val bubbleStyle: String = "rounded",
    val showMascot: Boolean = true,
    val followSystemTheme: Boolean = false,
    val showModeBar: Boolean = true,
    val showMcpStrip: Boolean = true,
    val showThinkingCards: Boolean = true,
    val defaultVoice: String = "ar-EG-SalmaNeural",
    val speechRate: Float = 1.0f,
    val stmCapacityThreshold: Int = 12,
    val revision: Long = 1L,
    val language: String = "ar",
)

data class UiNavigationActionItem(
    val target: String,
    val tab: String? = null,
    val message: String = "",
)

data class StmItemModel(
    val id: String,
    val sessionId: String,
    val mode: String,
    val kind: String,
    val content: String,
    val importance: Double,
    val status: String,
    val createdAt: String,
)

data class ConsolidationReportItem(
    val batchId: String,
    val triggerKind: String,
    val processedStm: Int,
    val promotedLtm: Int,
    val linkedSynapses: Int,
    val discardedNoise: Int,
    val summary: String,
    val undone: Boolean = false,
)

data class StmSnapshot(
    val pendingCount: Int,
    val capacityThreshold: Int,
    val items: List<StmItemModel>,
    val batches: List<ConsolidationReportItem>,
)

data class SshServerSummaryItem(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val username: String,
    val authKind: String,
    val hasPassword: Boolean,
    val hasPrivateKey: Boolean,
)

data class TerminalExecResult(
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val summary: String,
)

data class CliToolItem(
    val id: String,
    val displayName: String,
    val description: String,
    val binaryName: String,
    val defaultPort: Int,
    val apiBaseUrl: String,
    val defaultModel: String,
    val installed: Boolean,
    val running: Boolean,
    val pid: Int?,
    val remoteSshServerId: String?,
    val lastError: String? = null,
)

data class CliToolsSnapshot(
    val tools: List<CliToolItem>,
    val maxActiveCli: Int,
    val idleTimeoutSecs: Long,
    val activeCount: Int,
)

data class BrowserStateItem(
    val agentControlling: Boolean,
    val userTookControl: Boolean,
    val currentUrl: String,
    val currentTitle: String,
    val pendingCommands: Int,
    val lastPreviewHtml: String?,
)

data class BrowserCommandItem(
    val id: String,
    val action: String,
    val url: String?,
    val selector: String?,
    val text: String?,
    val script: String?,
    val html: String?,
)

data class CustomProviderItem(
    val id: String,
    val label: String,
    val baseUrl: String,
    val apiKey: String = "",
    val apiKeyPreview: String = "",
    val hasApiKey: Boolean = false,
    val modelIds: List<String> = emptyList(),
    val enabled: Boolean = true,
)

data class CustomProviderTestResult(
    val ok: Boolean,
    val latencyMs: Long,
    val message: String,
    val discoveredModels: List<String> = emptyList(),
)

data class McpVerifyTokenResult(
    val ok: Boolean,
    val id: String,
    val account: String? = null,
    val enabled: Boolean = false,
    val activeToolCount: Int = 0,
)

data class WebSearchItem(
    val title: String,
    val url: String,
    val snippet: String,
    val source: String,
)

data class WebSearchResponse(
    val query: String,
    val tierUsed: String,
    val providerUsed: String,
    val results: List<WebSearchItem>,
)

data class ExecutionStepItem(
    val index: Int = 0,
    val icon: String = "⚙️",
    val tool: String = "",
    val labelAr: String = "",
    val detail: String = "",
    val status: String = "running",
)

data class ChatProgressSnapshot(
    val turnId: String = "",
    val sessionId: String = "",
    val active: Boolean = false,
    val cancelled: Boolean = false,
    val currentStepLabel: String = "",
    val steps: List<ExecutionStepItem> = emptyList(),
)

data class SessionContextStatsItem(
    val sessionId: String,
    val messageCount: Int,
    val estimatedTokens: Int,
    val maxContextTokens: Int,
    val usagePercent: Int,
    val hasSummary: Boolean,
)

data class CompressContextResultItem(
    val sessionId: String,
    val compressedMessages: Int,
    val keptMessages: Int,
    val tokensBefore: Int,
    val tokensAfter: Int,
    val summary: String,
)

data class SlashCommandItem(
    val command: String,
    val label: String,
    val description: String,
    val kind: String = "builtin",
    val instructions: String = "",
)

data class ScheduledTaskItem(
    val id: String,
    val title: String,
    val prompt: String,
    val scheduleKind: String = "daily",
    val intervalMinutes: Long = 1440L,
    val enabled: Boolean = false,
    val lastRunAt: String? = null,
    val lastResult: String? = null,
    val lastStatus: String? = null,
)

data class BackupRestoreReportItem(
    val restoredBrain: Boolean,
    val restoredUiConfig: Boolean,
    val restoredState: Boolean,
    val restoredSettings: Boolean,
    val nodesCount: Int,
    val sessionsCount: Int,
    val skillsCount: Int,
)
