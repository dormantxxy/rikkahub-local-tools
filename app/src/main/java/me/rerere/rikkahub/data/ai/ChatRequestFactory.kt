package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.runAgent
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.ExpertRunOutcome
import me.rerere.rikkahub.data.ai.tools.buildExpertCreatorTools
import me.rerere.rikkahub.data.ai.tools.buildExpertDispatchTool
import me.rerere.rikkahub.data.ai.tools.dispatchLabels
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.ToolOutputPruneTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transformThinkTags
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Expert
import me.rerere.rikkahub.data.model.ExpertRun
import me.rerere.rikkahub.data.model.ExpertRunStep
import me.rerere.rikkahub.data.model.ExpertTeam
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.resolvedSystemPrompt
import me.rerere.rikkahub.data.repository.ExpertRunRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.memoryId
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "ChatRequestFactory"

/** 派发给专家的工具名，子代理的工具集里要排除它，否则会无限递归 */
private const val EXPERT_DISPATCH_TOOL_NAME = "send_message"

/**
 * 子代理里不能用的工具：
 * - send_message：会递归派发
 * - ask_user：子代理没有交互界面，问了也没人答，直接排除
 */
private val EXPERT_EXCLUDED_TOOLS = setOf(EXPERT_DISPATCH_TOOL_NAME, "ask_user")

/** 单个专家的最长执行时间，超时就中止，避免一个子代理把整轮对话拖死 */
private const val EXPERT_TIMEOUT_MS = 30 * 60 * 1000L

/**
 * 一轮对话的请求上下文，按会话固定的配置解析一次。
 *
 * 正常对话和压缩用同一份上下文组装请求，系统提示词、工具定义、参数和 sessionId 都相同，
 * 压缩请求的前缀才能和上一轮对话一致，命中提示词缓存。
 */
data class ChatTurnContext(
    val settings: Settings,
    val assistant: Assistant,
    val model: Model,
    val providerSetting: ProviderSetting,
    val conversationId: Uuid,
    val conversationSystemPrompt: String?,
    val workspaceCwd: String?,
    val memories: List<MemoryFile>,
    val tools: List<Tool>,
    /** 当前对话已召唤的专家，空列表时与普通对话完全一致 */
    val experts: List<Expert> = emptyList(),
    /** 当前对话已召唤的专家团（带主理人提示词） */
    val teams: List<ExpertTeam> = emptyList(),
    /** 会话开了「AI 生成专家」：只在这时把 create_expert / save_expert_team 工具和提示暴露给模型 */
    val expertCreator: Boolean = false,
    /** 本轮专家可用的市场技能（每轮读一次，所有专家共用，避免并行派发重复读盘） */
    val expertExtraSkills: List<me.rerere.rikkahub.data.skills.SkillMetadata> = emptyList(),
    /** 本轮专家派发标签（严格单射、零 UUID），工具 enum / 提示词 / 清洗三处同源 */
    val expertLabels: Map<Uuid, String> = emptyMap(),
)

/** 把会话变成发给模型的请求：系统提示词、上下文裁剪、输入输出转换都在这里 */
class ChatRequestFactory(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val chatToolFactory: ChatToolFactory,
    private val memoryRepository: MemoryRepository,
    templateTransformer: TemplateTransformer,
    workspaceRepository: WorkspaceRepository,
    localTools: me.rerere.rikkahub.data.ai.tools.local.LocalTools,
    private val skillManager: me.rerere.rikkahub.data.skills.SkillManager,
    private val settingsStore: SettingsStore,
    private val expertRunRepository: ExpertRunRepository,
    private val expertRemovalLedger: me.rerere.rikkahub.data.repository.ExpertRemovalLedger,
    private val expertRunRegistry: ExpertRunRegistry,
    private val skillMarket: me.rerere.rikkahub.data.skills.SkillMarket,
    private val httpClient: okhttp3.OkHttpClient,
) {
    private val inputTransformers: List<InputMessageTransformer> = listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
        templateTransformer,
        WorkspaceReminderTransformer(workspaceRepository, localTools),
    )

    private val outputTransformers: List<OutputMessageTransformer> = listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )

    /** 解析本轮的助手、模型、记忆和工具；MCP 服务名不合法时抛出 InvalidMcpServerNamesException */
    suspend fun createContext(settings: Settings, conversation: Conversation): ChatTurnContext {
        // 模型、思考级别、搜索、工具等以会话上固定的配置为准
        val assistant = settings.getAssistantOf(conversation)
        val conversationModel = settings.getChatModelOf(conversation)
        // 会话召唤了专家才注册 send_message，否则请求与普通对话完全一致
        // 专家团展开成成员：显示时只显示团名，派发时团内每位专家都可用
        val teams = settings.expertTeams.filter { it.id in conversation.expertTeamIds }
        val teamExpertIds = teams.flatMap { it.expertIds }.toSet()
        val experts = settings.experts.filter { it.id in conversation.expertIds || it.id in teamExpertIds }
        // 开了「AI 生成」才追加创建专家/团的工具；放在这里让对话、压缩等所有请求前缀一致
        val creatorTools = if (conversation.expertCreator) buildExpertCreatorTools(settingsStore, skillManager, skillMarket, httpClient, workDirProvider = { conversation.workspaceCwd }) else emptyList()

        // 单专家直接聊：只召唤了一位专家、没召唤团，且会话选了直接模式 → 整个对话由该专家回复，
        // 不注册 send_message、不注入编排者提示词
        val directExpert = experts.singleOrNull()?.takeIf { conversation.expertDirect && teams.isEmpty() }
        val expertExtraSkills = if (directExpert != null || experts.isNotEmpty()) {
            kotlinx.coroutines.withContext(Dispatchers.IO) { skillManager.listExpertSkills() }
        } else {
            emptyList()
        }
        if (directExpert != null) {
            val expertModel = resolveExpertModel(settings, directExpert, conversationModel)
                ?: throw IllegalStateException("No chat model selected")
            val expertProvider = expertModel.findProvider(settings.providers) ?: error("Provider not found")
            val expertAssistant = assistant.asExpertAssistant(directExpert, expertModel)
            return ChatTurnContext(
                settings = settings,
                assistant = expertAssistant,
                model = expertModel,
                providerSetting = expertProvider,
                conversationId = conversation.id,
                conversationSystemPrompt = conversation.customSystemPrompt,
                workspaceCwd = conversation.workspaceCwd,
                memories = emptyList(),
                tools = chatToolFactory.createTools(
                    settings = settings,
                    assistant = expertAssistant,
                    model = expertModel,
                    conversationId = conversation.id,
                    workspaceCwd = conversation.workspaceCwd,
                    extraSkills = expertExtraSkills,
                ) + creatorTools,
                expertCreator = conversation.expertCreator,
                expertExtraSkills = expertExtraSkills,
            )
        }

        val model = conversationModel ?: throw IllegalStateException("No chat model selected")
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        val base = ChatTurnContext(
            settings = settings,
            assistant = assistant,
            model = model,
            providerSetting = provider,
            conversationId = conversation.id,
            conversationSystemPrompt = conversation.customSystemPrompt,
            workspaceCwd = conversation.workspaceCwd,
            memories = if (assistant.enableMemory) memoryRepository.getFiles(assistant.memoryId) else emptyList(),
            // 先把工具定下来，再补 send_message：专家派发工具要引用本轮的上下文，构造顺序反了拿不到
            tools = chatToolFactory.createTools(
                settings = settings,
                assistant = assistant,
                model = model,
                conversationId = conversation.id,
                workspaceCwd = conversation.workspaceCwd,
            ) + creatorTools,
            expertCreator = conversation.expertCreator,
            expertExtraSkills = expertExtraSkills,
        )
        if (experts.isEmpty()) return base
        val expertLabels = dispatchLabels(settings.experts)
        val dispatchTool = buildExpertDispatchTool(
            experts = experts,
            teams = teams,
            labels = expertLabels,
            isExpertAvailable = { expertId -> !expertRemovalLedger.isRemoved(conversation.id, expertId) },
            removedExpertsBlock = {
                buildRemovedExpertsBlock(
                    conversationId = conversation.id,
                    ledger = expertRemovalLedger,
                    visibleNames = experts.filter { !expertRemovalLedger.isRemoved(conversation.id, it.id) }
                        .map { it.name.trim() }.toSet(),
                )
            },
        ) { toolCallId, expert, task ->
            runExpert(base, expert, task, toolCallId)
        }
        return base.copy(
            tools = base.tools + dispatchTool,
            experts = experts,
            teams = teams,
            expertLabels = expertLabels,
        )
    }

    /** 专家配的模型：模型和 provider 都在才算数，否则回退会话模型（避免拿 A 家 model 去调 B 家接口） */
    private fun resolveExpertModel(settings: Settings, expert: Expert, fallback: Model?): Model? {
        val configured = expert.chatModelId?.let { settings.findModelById(it) }
        return configured?.takeIf { it.findProvider(settings.providers) != null } ?: fallback
    }

    /** 专家的模型、提示词、工具子集、技能和深度思考套到会话助手上，子代理与单专家直接聊共用 */
    private fun Assistant.asExpertAssistant(expert: Expert, expertModel: Model): Assistant = copy(
        // 不换 id：模板（TemplateTransformer 按 assistant.id 找 messageTemplate）、用量归属等
        // 都按会话助手来，专家只是换掉配置；换成专家 id 会查不到助手模板导致崩溃
        name = expert.name.ifBlank { name },
        systemPrompt = expert.resolvedSystemPrompt(),
        chatModelId = expertModel.id,
        temperature = expert.temperature ?: temperature,
        reasoningLevel = expert.reasoningLevel,
        localTools = expert.localTools ?: localTools,
        enabledSkills = expert.enabledSkills.orEmpty(),
        enableMemory = false,
        enableRecentChatsReference = false,
        // 单专家直接对话时不让会话自定义 system prompt 顶掉专家人设
        allowConversationSystemPrompt = false,
    )

    /**
     * 跑一个专家子代理：独立上下文、专家的模型/工具/技能，只把最终文本回传给编排者。
     *
     * 权限完全跟随主对话：需审批的工具在子代理里没有审批界面，只跳过那一次调用并把原因回给专家，
     * 专家换写法或换工具继续把剩余任务做完，绝不因此中止整个子代理。
     */
    private suspend fun runExpert(
        context: ChatTurnContext,
        expert: Expert,
        task: String,
        runId: String? = null,
    ): ExpertRunOutcome {
        val settings = context.settings
        val expertModel = resolveExpertModel(settings, expert, context.model) ?: context.model
        val providerSetting = expertModel.findProvider(settings.providers)
            ?: context.providerSetting
        val expertAssistant = context.assistant.asExpertAssistant(expert, expertModel)
        val tools = chatToolFactory.createTools(
            settings = settings,
            assistant = expertAssistant,
            model = expertModel,
            conversationId = context.conversationId,
            workspaceCwd = context.workspaceCwd,
            extraSkills = context.expertExtraSkills,
        ).filterNot { it.name in EXPERT_EXCLUDED_TOOLS }
            .map(::wrapExpertApprovalAsSkip)
        val request = AgentRequest(
            provider = usageRecorder.wrap(
                providerManager.getProviderByType(providerSetting),
                UsageTag(UsageSource.CHAT, context.assistant.id, context.conversationId),
            ),
            providerSetting = providerSetting,
            messages = listOf(UIMessage.user(task)),
            tools = tools,
            stream = true,
            retry = settings.retryPolicy(),
        )
        val baseHooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                val system = buildString {
                    append(expertAssistant.systemPrompt)
                    tools.forEach { tool ->
                        appendLine()
                        append(tool.systemPrompt(expertModel, messages))
                    }
                }
                val requestMessages = buildList {
                    if (system.isNotBlank()) add(UIMessage.system(prompt = system).copy(isSynthetic = true))
                    addAll(messages)
                }
                return StepRequest(
                    messages = requestMessages,
                    params = TextGenerationParams(
                        model = expertModel,
                        temperature = expertAssistant.temperature,
                        topP = expertAssistant.topP,
                        maxTokens = expertAssistant.maxTokens,
                        tools = tools,
                        reasoningLevel = expertAssistant.reasoningLevel,
                        customHeaders = buildList {
                            addAll(expertAssistant.customHeaders)
                            addAll(expertModel.customHeaders)
                        },
                        customBody = buildList {
                            addAll(expertAssistant.customBodies)
                            addAll(expertModel.customBodies)
                        },
                        sessionId = "${context.conversationId}-expert-${expert.id}",
                    ),
                )
            }
        }

        // 运行记录（expert_runs）：给界面看思考与工具调用，不进发给模型的上下文
        val trackingId = runId?.takeIf { it.isNotBlank() }?.let { "${context.conversationId}\u0000$it" }
        var expertRun: ExpertRun? = if (trackingId != null) {
            ExpertRun(
                id = trackingId,
                conversationId = context.conversationId.toString(),
                expertId = expert.id.toString(),
                expertName = expert.name.ifBlank { "未命名专家" },
                expertIcon = expert.icon,
                modelName = expertModel.displayName.ifBlank { expertModel.modelId },
                status = "running",
                createdAt = System.currentTimeMillis(),
            ).also { run -> expertRunRepository.save(run) }
        } else {
            null
        }
        val removalSignal = kotlinx.coroutines.CompletableDeferred<Unit>()
        val latestRawMessage = java.util.concurrent.atomic.AtomicReference<UIMessage?>(null)
        val progressChannel = Channel<ExpertRun>(Channel.CONFLATED)
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val writerJob = writerScope.launch {
            for (snapshot in progressChannel) expertRunRepository.persistProgress(snapshot)
        }
        val finishedOnce = java.util.concurrent.atomic.AtomicBoolean(false)

        suspend fun publishStepSnapshot(message: UIMessage) {
            if (finishedOnce.get()) return
            val current = expertRun ?: return
            val steps = withContext(Dispatchers.Default) { message.toExpertRunSteps() }
            if (finishedOnce.get()) return
            val updated = current.copy(steps = steps)
            expertRun = updated
            expertRunRepository.publishActive(updated)
            progressChannel.trySend(updated)
        }

        suspend fun finishRun(status: String, error: String = "") {
            if (!finishedOnce.compareAndSet(false, true)) return
            val current = expertRun
            val rawMessage = latestRawMessage.get()
            val finalSteps = if (current != null && rawMessage != null) {
                withContext(Dispatchers.Default) {
                    runCatching { rawMessage.toExpertRunSteps() }.getOrDefault(current.steps)
                }
            } else {
                current?.steps.orEmpty()
            }
            val now = System.currentTimeMillis()
            val finished = current?.copy(
                status = status,
                error = error,
                finishedAt = now,
                steps = finalSteps.map { st -> if (st.finishedAt == null) st.copy(finishedAt = now) else st },
            )
            if (finished != null) expertRun = finished
            if (trackingId != null) {
                expertRunRegistry.unregister(context.conversationId, expert.id, runId!!, removalSignal)
            }
            withContext(NonCancellable) {
                progressChannel.close()
                withTimeoutOrNull(2000) { writerJob.join() }
                if (finished != null) expertRunRepository.finish(finished)
            }
        }

        val hooks = object : AgentHooks by baseHooks {
            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int): UIMessage {
                latestRawMessage.set(message)
                publishStepSnapshot(message)
                return message
            }

            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                val current = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
                    ?: latestRawMessage.get()
                if (current != null) publishStepSnapshot(current)
                return baseHooks.prepareStep(messages)
            }
        }

        var finishReason: AgentFinishReason? = null
        var result = ""
        var failedMessage: String? = null
        var timeoutHit = false
        val removedByUser = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            if (trackingId != null) {
                expertRunRegistry.register(context.conversationId, expert.id, runId!!, removalSignal)
            }
            coroutineScope {
                val collectJob = launch {
                    try {
                        val timedOut = withTimeoutOrNull(EXPERT_TIMEOUT_MS) {
                            runAgent(request, hooks).collect { event ->
                                when (event) {
                                    is AgentEvent.MessageUpdated -> latestRawMessage.set(event.message)

                                    is AgentEvent.Finished -> {
                                        latestRawMessage.set(event.message)
                                        finishReason = event.reason
                                        result = event.message.toText()
                                    }

                                    else -> Unit
                                }
                            }
                        } == null
                        if (timedOut) timeoutHit = true
                    } catch (e: CancellationException) {
                        if (removedByUser.get() || removalSignal.isCompleted) {
                            finishRun("removed_by_user", "专家已被用户移除，任务中止")
                        } else {
                            finishRun("cancelled")
                            throw e
                        }
                    } catch (e: Throwable) {
                        val message = "专家执行出错：${e.message ?: e.javaClass.simpleName}"
                        finishRun("failed", message)
                        failedMessage = message
                    }
                }
                val watcher = launch {
                    removalSignal.await()
                    removedByUser.set(true)
                    collectJob.cancel()
                }
                try {
                    collectJob.join()
                } finally {
                    watcher.cancel()
                }
            }
        } catch (e: CancellationException) {
            finishRun("cancelled")
            throw e
        } finally {
            writerScope.cancel()
        }

        failedMessage?.let { return ExpertRunOutcome(it, "error") }
        if (removedByUser.get()) {
            finishRun("removed_by_user", "专家已被用户移除，任务中止")
            return ExpertRunOutcome(
                "专家已被用户移除，任务中止。请基于其它专家的已完成结果或你自己的能力直接答复用户，不要再次派发给该专家。",
                "removed",
            )
        }
        if (timeoutHit) {
            val message = "[专家超过 ${EXPERT_TIMEOUT_MS / 60_000} 分钟未完成，已中止]"
            finishRun("timeout", message)
            return ExpertRunOutcome(message, "timeout")
        }
        val reason = finishReason
        val note = when (reason) {
            is AgentFinishReason.AwaitingApproval -> "\n\n[有工具需要审批未执行，专家已提前结束]"
            AgentFinishReason.StepLimitReached -> "\n\n[已达到专家的步数上限，结果可能不完整]"
            else -> ""
        }
        val status = when (reason) {
            is AgentFinishReason.AwaitingApproval -> "awaiting_approval"
            AgentFinishReason.StepLimitReached -> "step_limit"
            AgentFinishReason.Paused -> "paused"
            else -> "completed"
        }
        finishRun(status, note.trim())
        val outcomeStatus = if (status == "completed") "ok" else status
        return ExpertRunOutcome(result.trim() + note, outcomeStatus)
    }

    /**
     * 本轮交给 runAgent 的请求和钩子。[messages] 的最后一条是助手消息时从它继续，否则新建一条助手消息。
     * [processingStatus] 用来显示 OCR 这类输入转换的进度；[takePendingParts] 取出要在请求模型前写进助手消息的通知。
     * [pauseAfterTools] 在一批工具执行完之后调用，返回 true 时这次运行以 Paused 结束。
     */
    fun createAgent(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?>,
        takePendingParts: suspend () -> List<UIMessagePart> = { emptyList() },
        pauseAfterTools: (UIMessage) -> Boolean = { false },
    ): Pair<AgentRequest, AgentHooks> {
        val request = AgentRequest(
            provider = usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.CHAT, turn.assistant.id, turn.conversationId),
            ),
            providerSetting = turn.providerSetting,
            messages = messages,
            tools = turn.tools,
            stream = turn.assistant.streamOutput,
            retry = turn.settings.retryPolicy(),
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                Log.i(TAG, "prepareStep: ${turn.model.id}")
                return buildStep(turn, messages, processingStatus)
            }

            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.transforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .onGenerationFinish(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun pendingParts() = takePendingParts()

            override suspend fun shouldPause(message: UIMessage) = pauseAfterTools(message)
        }
        return request to hooks
    }

    /**
     * 生成压缩摘要。
     *
     * 请求按正常对话组装（系统提示词、工具定义、参数和 sessionId 都相同），只在末尾追加压缩指令，
     * 前缀与上一轮对话一致，可以命中提示词缓存，模型也能看到工具调用和结果。
     * 工具定义必须保留：它属于请求前缀，去掉或改动 tool_choice 都会让缓存失效。
     */
    suspend fun generateCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
    ): String {
        // 组装请求要把全部历史过一遍输入转换器，长对话要算好几秒：不能放在调用方的主线程上，
        // 这段纯计算里也检查不到取消。放进独立的协程，调用方取消时 await 立刻返回、不用等它算完；
        // 没算完的那份同时被取消，在下一个挂起点停下，最迟在发出请求之前
        val work = CoroutineScope(Dispatchers.IO).async { requestCompressionSummary(turn, messages, compressPrompt) }
        return try {
            work.await()
        } finally {
            work.cancel()
        }
    }

    private suspend fun requestCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
    ): String {
        // 压缩要总结全部历史，不裁剪工具输出：原文才能写进摘要
        val (requestMessages, params) = buildStep(turn, messages, pruneToolOutputs = false)
        // 压缩指令不经过输入转换器，模板转换器会把其中的花括号当成模板语法
        val result = withRetry(
            policy = turn.settings.retryPolicy(),
            onRetry = { Log.w(TAG, "Compression request failed, retrying in ${it.delay}", it.cause) },
        ) {
            usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.COMPRESSION, turn.assistant.id, turn.conversationId),
            ).generateText(
                providerSetting = turn.providerSetting,
                messages = requestMessages + UIMessage.user(compressPrompt),
                // 助手的输出上限是给聊天回复定的，结构化摘要写不完会被截断；max_tokens 不属于请求前缀，改了不影响缓存
                params = params.copy(maxTokens = null),
            )
        }
        val summary = result.message.compressionSummaryOrNull()
            ?: error(context.getString(R.string.chat_page_compress_tool_call_response))
        return summary.ifBlank { error("Failed to generate compressed summary") }
    }

    /** 一步请求实际发出的消息和参数；正常对话和压缩共用，二者的请求前缀必须一致才能命中提示词缓存 */
    private suspend fun buildStep(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        /** 是否在发送前裁剪旧工具输出；压缩摘要需要原文，传 false */
        pruneToolOutputs: Boolean = true,
    ): StepRequest {
        val assistant = turn.assistant
        val requestMessages = buildList {
            val system = buildString {
                val effectiveSystemPrompt =
                    if (assistant.allowConversationSystemPrompt && !turn.conversationSystemPrompt.isNullOrBlank()) {
                        turn.conversationSystemPrompt
                    } else {
                        assistant.systemPrompt
                    }
                if (effectiveSystemPrompt.isNotBlank()) {
                    append(effectiveSystemPrompt)
                }

                // 记忆
                if (assistant.enableMemory) {
                    appendLine()
                    append(buildMemoryPrompt(turn.memories))
                }
                // 工具prompt
                turn.tools.forEach { tool ->
                    appendLine()
                    append(tool.systemPrompt(turn.model, messages))
                }
                // 召唤了专家：追加可用专家清单和派发规则，编排者据此决定把任务交给谁
                if (turn.experts.isNotEmpty()) {
                    appendLine()
                    val visibleExperts = turn.experts.filterNot { expertRemovalLedger.isRemoved(turn.conversationId, it.id) }
                    append(buildExpertDispatchPrompt(visibleExperts, turn.teams, turn.expertLabels))
                }
                // 只有用户点了「AI 生成」才提示模型可以创建专家/团；没开时一个字都不提
                if (turn.expertCreator) {
                    appendLine()
                    append(EXPERT_CREATOR_HINT)
                }
            }
            if (system.isNotBlank()) {
                add(UIMessage.system(prompt = system).copy(isSynthetic = true))
            }
            addAll(
                messages.limitContext(assistant.contextMessageLimit)
                    .withContinuationHint()
                    .sanitizeExpertHistoryForModel(turn, expertRemovalLedger),
            )
        }.transforms(
            transformers = inputTransformers,
            context = context,
            model = turn.model,
            assistant = assistant,
            settings = turn.settings,
            processingStatus = processingStatus,
            workspaceCwd = turn.workspaceCwd,
        ).let {
            if (pruneToolOutputs && turn.settings.displaySetting.pruneToolOutputs) {
                ToolOutputPruneTransformer.prune(it)
            } else {
                it
            }
        }.expandNotices()
        val params = TextGenerationParams(
            model = turn.model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            tools = turn.tools,
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(turn.model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(turn.model.customBodies)
            },
            sessionId = turn.conversationId.toString(),
        )
        return StepRequest(requestMessages, params)
    }
}

/** 「AI 生成」开启时追加到系统提示词的一句说明；未开启时不出现 */
private const val EXPERT_CREATOR_HINT =
    "用户已开启「让模型创建专家 / AI 生成」。当用户要求创建、修改、删除专家或专家团，或安装、编辑、卸载技能时使用对应工具：" +
        "专家与团：list_expert_studio、create_expert、update_expert、delete_expert、save_expert_team、delete_expert_team；" +
        "技能市场：search_skill_market、install_market_skill；网络或工作区技能：install_skill_from_url、install_skill_from_path、create_skill_from_content；" +
        "已安装技能维护：read_expert_skill、edit_expert_skill、uninstall_expert_skill。\n" +
        "规则：1）用户明确要求时才操作，没要求不主动做；定位专家、专家团、成员或指定模型一律按名称（name / member_names / assign_to / chat_model）传参，不用填编号类参数；\n" +
        "2）技能装上只是进已安装列表，要让某位专家用上必须给它 enabled_skills 或在安装工具传 assign_to（填专家名称）；技能名取安装返回的 installed_name；\n" +
        "3）修改专家只传要改的字段；新建的专家/团和已装技能只进列表，用户勾选后才参与当前对话。专家和专家团头像用 icon 参数：可填内置头像 key（见 list_expert_studio kind=options 的 icon_options）或直接填 https 图片链接。"

private const val CONTINUATION_HINT =
    "The conversation history before this point was replaced by the summary above. " +
        "If a task was in progress, continue it from where it left off: do not reply to the summary itself, " +
        "and do not ask the user to repeat anything."

/**
 * 检查点后面不是用户消息时（一轮中途压缩，后面直接是助手的回复或什么都没有），告诉模型接着干活，
 * 否则它会把摘要当成用户发来的内容去回应。
 *
 * 按"后面不是用户消息"而不是"在末尾"判断：这一轮之后的请求里检查点仍然带着这段话，前缀不变，不影响提示词缓存。
 */
internal fun List<UIMessage>.withContinuationHint(): List<UIMessage> {
    val index = indexOfLast { it.isContextCheckpoint }
    if (index < 0 || getOrNull(index + 1)?.role == MessageRole.USER) return this
    val checkpoint = this[index]
    return toMutableList().also {
        it[index] = checkpoint.copy(parts = checkpoint.parts + UIMessagePart.Text(CONTINUATION_HINT))
    }
}

/**
 * 取出压缩请求回复里的摘要正文。
 *
 * 指令要求不调用工具，模型仍可能发起调用。这时附带的文本只是"我先看看文件"之类的说明，
 * 当成摘要保存会让之后的请求丢掉全部历史，所以返回 null 交给调用方报错。
 * 压缩请求不经过输出转换器，正文开头的 <think> 思考内容也要在这里剥掉，否则会存进摘要。
 */
internal fun UIMessage.compressionSummaryOrNull(): String? {
    if (getTools().isNotEmpty()) return null
    return listOf(this)
        .transformThinkTags(now = Clock.System.now(), generationFinished = true)
        .single()
        .toText()
        .trim()
}

/**
 * 输出转换只处理这一步新生成的 part：之前步骤的内容已经处理过，再处理一遍会让正则这类改写叠加，
 * 也能让每一步开头的 <think> 都被识别出来。
 */
internal suspend fun UIMessage.transformNewParts(
    newPartsFrom: Int,
    transform: suspend (List<UIMessage>) -> List<UIMessage>,
): UIMessage {
    val transformed = transform(listOf(copy(parts = parts.drop(newPartsFrom)))).single()
    return transformed.copy(parts = parts.take(newPartsFrom) + transformed.parts)
}

/** 标题、建议、记忆整理这类后台请求的参数：只带模型自己的自定义请求头和请求体 */
internal fun backgroundTextGenerationParams(
    model: Model,
    sessionId: Uuid,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
    sessionId = sessionId.toString(),
)

internal fun Settings.retryPolicy() =
    if (networkSetting.enableAutoRetry) RetryPolicy.NETWORK else RetryPolicy.NONE

/** 专家名/描述写进提示词前转义 XML 标记，避免自定义名字里带 < > 破坏清单结构 */
private fun String.escapePromptText(): String =
    replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

/**
 * 编排者看到的专家清单与派发规则（对齐 WorkBuddy 的提示词）。
 *
 * 召唤了专家团时，额外追加团队段：主理人提示词（工作流/质量关卡）+ 成员清单 + 团队铁律。
 * 用户只需在输入框写需求；召唤了哪些专家，由模型自己判断该派给谁。
 */
/** 被移除专家提示块：每步 live 读台账，让主模型明确知道哪些专家已不可用 */
private fun buildRemovedExpertsBlock(
    conversationId: Uuid,
    ledger: me.rerere.rikkahub.data.repository.ExpertRemovalLedger,
    visibleNames: Set<String> = emptySet(),
): String {
    val removed = ledger.removedOf(conversationId)
        .filter { (_, name) -> name.trim() !in visibleNames }
        .distinctBy { it.second.trim().lowercase() }
    if (removed.isEmpty()) return ""
    return buildString {
        appendLine("<removed_experts>")
        appendLine("以下专家已被用户移除，不再可用：")
        removed.forEach { (_, name) ->
            appendLine("- name: ${name.escapePromptText()}")
        }
        appendLine("不要再调用 send_message 派发给这些专家；相关未完成任务请改派其他可用专家，或直接回答用户。")
        append("</removed_experts>")
    }
}

/** 编排者看到的专家清单与派发规则：全程只用派发标签（专家名字），不出现任何专家 UUID */
internal fun buildExpertDispatchPrompt(
    experts: List<Expert>,
    teams: List<ExpertTeam> = emptyList(),
    labelMap: Map<Uuid, String> = emptyMap(),
): String {
    fun labelOf(e: Expert): String =
        labelMap[e.id]?.takeIf { it.isNotBlank() } ?: e.name.trim().ifBlank { "未命名专家" }
    val expertById = experts.associateBy { it.id }
    return buildString {
        appendLine("<available_experts>")
        appendLine("你是主对话的编排者：本轮任务适合交给清单中专家处理的，调用 send_message 派发，expert 参数照抄下方专家名字。")
        appendLine("不要派发给专家团名或自造名字；专家看不到当前对话历史，message 必须写清目标、必要背景与文件路径、约束和预期产出。")
        appendLine("互不依赖的派发可以在同一步并行发出；收到专家结果后由你核验并汇总给用户。仅当没有合适专家时直接回答。")
        appendLine()
        appendLine("可用专家：")
        experts.forEach { expert ->
            appendLine("- name: ${labelOf(expert).escapePromptText()}")
            if (expert.description.isNotBlank()) {
                appendLine("  description: ${expert.description.trim().escapePromptText()}")
            }
        }
        append("</available_experts>")

        if (teams.size > 1) {
            appendLine()
            appendLine("注意：当前召唤了多个专家团，按用户任务选择最相关的团或成员派发，不要把所有团机械地全部派一遍。")
        }

        teams.forEach { team ->
            val members = team.expertIds.mapNotNull { expertById[it] }.distinctBy { it.id }
            if (members.isEmpty()) return@forEach
            val teamNameAttr = team.name.escapePromptText().replace("\"", "&quot;")
            appendLine()
            appendLine()
            appendLine("<expert_team name=\"$teamNameAttr\">")
            if (team.leadPrompt.isNotBlank()) {
                appendLine("按下面的团队流程协调成员工作：")
                appendLine("<team_sop>")
                appendLine(team.leadPrompt.trim())
                appendLine("</team_sop>")
            } else {
                appendLine("团队流程：根据任务选择合适成员，按顺序或并行派发并复核产出，直到完成。")
            }
            appendLine("可派成员（expert 填这些名字）：${members.joinToString("、") { labelOf(it).escapePromptText() }}")
            appendLine("成员之间不能直接通信，交接由你经 send_message 中转；不要把团队说明原样展示给用户。")
            append("</expert_team>")
        }
    }
}

private val EXPERT_RESULT_OPEN_TAG = Regex("""^\s*<expert_result\b[^>]*>""", RegexOption.IGNORE_CASE)
private val EXPERT_ID_ATTR = Regex("""\s+expert_id\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)""", RegexOption.IGNORE_CASE)
private val EXPERT_UUID_TOKEN = Regex(
    """\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""",
)

/**
 * 只清洗发给模型副本里的 send_message 历史（不改 DB 原文）：
 * - input 里的专家 UUID 换成派发标签（未知 UUID 兜底「已移除的专家」），非 UUID 原样保留以保证幂等；
 * - output 根标签删 expert_id 属性、JSON 错误文本里的 UUID 换成标签；普通文本与其它工具一律不动。
 */
private fun List<UIMessage>.sanitizeExpertHistoryForModel(
    turn: ChatTurnContext,
    ledger: me.rerere.rikkahub.data.repository.ExpertRemovalLedger,
): List<UIMessage> {
    val allSettingsExperts = (turn.settings.experts + turn.experts).distinctBy { it.id }
    val labels = dispatchLabels(allSettingsExperts).toMutableMap()
    turn.expertLabels.forEach { (id, label) -> labels[id] = label }
    val uuidToLabel = HashMap<String, String>()
    allSettingsExperts.forEach { e ->
        val label = labels[e.id]?.takeIf { it.isNotBlank() } ?: e.name.trim().ifBlank { "未命名专家" }
        uuidToLabel[e.id.toString().lowercase()] = label
    }
    ledger.removedOf(turn.conversationId).forEach { (id, name) ->
        uuidToLabel.putIfAbsent(id.toString().lowercase(), name.trim().ifBlank { "已移除的专家" })
    }

    fun resolveRaw(raw: String): String {
        val uuid = runCatching { Uuid.parse(raw.trim()) }.getOrNull() ?: return raw
        return uuidToLabel[uuid.toString().lowercase()] ?: "已移除的专家"
    }

    fun cleanOutputPart(part: UIMessagePart): UIMessagePart {
        if (part !is UIMessagePart.Text) return part
        val text = part.text
        val m = EXPERT_RESULT_OPEN_TAG.find(text)
        if (m != null) {
            val cleanedTag = m.value.replace(EXPERT_ID_ATTR, "")
            if (cleanedTag == m.value) return part
            return part.copy(text = text.substring(0, m.range.first) + cleanedTag + text.substring(m.range.last + 1))
        }
        if (text.trimStart().startsWith("{") && text.contains("\"error\"") && EXPERT_UUID_TOKEN.containsMatchIn(text)) {
            val scrubbed = EXPERT_UUID_TOKEN.replace(text) { match ->
                uuidToLabel[match.value.lowercase()] ?: "已移除的专家"
            }
            if (scrubbed != text) return part.copy(text = scrubbed)
        }
        return part
    }

    var anyChanged = false
    val result = map { message ->
        var msgChanged = false
        val newParts = message.parts.map { part ->
            if (part !is UIMessagePart.Tool || part.toolName != "send_message") return@map part
            var newInput = part.input
            val obj = runCatching { JsonInstant.parseToJsonElement(part.input) }.getOrNull() as? JsonObject
            if (obj != null) {
                val prim = (obj["expert"] ?: obj["expert_id"]) as? JsonPrimitive
                val raw = if (prim != null && prim.isString) prim.contentOrNull else null
                if (!raw.isNullOrBlank()) {
                    val resolved = resolveRaw(raw)
                    newInput = buildJsonObject {
                        put("expert", resolved)
                        obj["message"]?.let { put("message", it) }
                        obj.keys.filter { it != "expert" && it != "expert_id" && it != "message" }
                            .sorted()
                            .forEach { key -> put(key, obj[key] ?: JsonNull) }
                    }.toString()
                }
            }
            val newOutput = part.output.map { cleanOutputPart(it) }
            if (newInput != part.input || newOutput != part.output) {
                msgChanged = true
                part.copy(input = newInput, output = newOutput)
            } else {
                part
            }
        }
        if (msgChanged) {
            anyChanged = true
            message.copy(parts = newParts)
        } else {
            message
        }
    }
    return if (anyChanged) result else this
}

/**
 * 详情页运行步骤存储：大幅放宽单步上限至 10 万字并清理落单代理字符。
 * 主模型拿到的专家结果不经这里（在 ExpertTool 里全文无截断返回）；
 * 这里设 10 万字上限只为防止单行 stepsJson 超过 Android SQLite CursorWindow 2MB 上限导致详情页整行读不出。
 */
private fun String.cleanStep(): String =
    if (length <= 100_000) replaceLoneSurrogates() else substring(0, 100_000).replaceLoneSurrogates()

/**
 * 子代理工具包装：权限规则完全沿用主对话工具原本的 needsApproval 判定，但把审批挂起改成「逐条跳过」。
 *
 * 原逻辑由 AgentLoop 把需审批调用标 Pending 并整轮以 AwaitingApproval 结束，导致专家跑到一半直接中止；
 * 且同一批里只要一条要审批，其它免审批的调用也一起被卡住不执行。
 *
 * 这里对 AgentLoop 声明 needsApproval = false，真正的原判定放进 execute / executeWithId 里逐条检查：
 * - 原判定 false（主对话免审批）：原样直接执行；
 * - 原判定 true（主对话需审批）：本条不执行，返回带 skipped=true 的工具结果给专家模型，
 *   专家收到后继续下一步、换写法或换工具把活干完，最终完整结果照常回传主对话。
 */
private fun wrapExpertApprovalAsSkip(tool: Tool): Tool {
    val originalNeedsApproval = tool.needsApproval
    val originalExecute = tool.execute
    val originalExecuteWithId = tool.executeWithId
    val skipIfNeedsApproval: (JsonElement) -> List<UIMessagePart>? = { args ->
        val needApproval = runCatching { originalNeedsApproval(args) }.getOrDefault(true)
        if (needApproval) {
            listOf(
                UIMessagePart.Text(
                    text = buildJsonObject {
                        put("skipped", true)
                        put(
                            "error",
                            "本次 ${tool.name} 调用按主对话的审批规则需要用户确认，但专家子代理无法弹出审批窗口，已跳过这一次（未执行，专家任务继续，不会中止）。",
                        )
                        put(
                            "hint",
                            "请换一种不会触发审批的写法或改用其它免审批工具继续完成剩余工作（例如脚本里的提示文本若含有高危命令字样会被误判，可改写提示文案避开）；若这一步确实必须执行，请在最终回复中写清要执行的工具、参数和原因，交由主对话向用户发起审批。",
                        )
                    }.toString(),
                ),
            )
        } else {
            null
        }
    }
    return tool.copy(
        needsApproval = { false },
        executeWithId = if (originalExecuteWithId != null) {
            { toolCallId, args -> skipIfNeedsApproval(args) ?: originalExecuteWithId.invoke(toolCallId, args) }
        } else {
            null
        },
        execute = { args -> skipIfNeedsApproval(args) ?: originalExecute(args) },
    )
}

/** 把专家子代理的消息 parts 转成运行记录步骤（思考 / 回复文本 / 工具调用） */
private fun UIMessage.toExpertRunSteps(): List<ExpertRunStep> = parts.mapNotNull { part ->
    when (part) {
        is UIMessagePart.Reasoning -> ExpertRunStep(
            type = "reasoning",
            text = part.reasoning.cleanStep(),
            startedAt = part.createdAt.toEpochMilliseconds(),
            finishedAt = part.finishedAt?.toEpochMilliseconds(),
        )

        is UIMessagePart.Text -> part.text.takeIf { it.isNotBlank() }?.let { text ->
            ExpertRunStep(type = "text", text = text.cleanStep())
        }

        is UIMessagePart.Tool -> {
            val outputText = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            // 只有执行完且看起来像 JSON 时才解析 error（流式期间 null 输出不用每 chunk 解析一次）
            val isError = part.isExecuted && outputText.startsWith("{") && outputText.contains("\"error\"") &&
                runCatching {
                    JsonInstant.parseToJsonElement(outputText).jsonObject["error"]
                }.getOrNull().let { it != null && it !is JsonNull }
            ExpertRunStep(
                type = "tool",
                toolName = part.toolName,
                toolCallId = part.toolCallId,
                input = part.input.cleanStep(),
                output = outputText.cleanStep(),
                status = when {
                    part.isExecuted -> if (isError) "error" else "done"
                    part.startedAt != null -> "running"
                    else -> "pending"
                },
                startedAt = part.startedAt?.toEpochMilliseconds() ?: 0L,
                finishedAt = part.finishedAt?.toEpochMilliseconds(),
            )
        }

        else -> null
    }
}
