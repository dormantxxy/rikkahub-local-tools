package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.skills.ExpertSkillMarketMeta
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillMarket

internal fun buildSkillMarketStudioTools(
    skillMarket: SkillMarket,
    skillManager: SkillManager,
    settingsStore: SettingsStore,
): List<Tool> = listOf(
    searchSkillMarketTool(skillMarket, skillManager),
    installMarketSkillTool(skillMarket, skillManager, settingsStore),
)

private fun searchSkillMarketTool(skillMarket: SkillMarket, skillManager: SkillManager): Tool =
    StudioCommon.studioTool(
        name = "search_skill_market",
        description = "搜索内置技能市场（或按分类浏览 / 查看分类列表 / 预览某个市场技能详情）。传 market_id 时返回该市场技能的详情与 SKILL.md 原文预览；否则按 query/category 搜索分页。安装市场技能用 install_market_skill。",
        parallelizable = true,
        props = {
            put("market_id", StudioCommon.prop("string", "可选：指定市场技能 id，进入详情预览模式（返回 SKILL.md 预览）"))
            put("action", StudioCommon.prop("string", "search（默认，搜索/浏览）或 categories（列出可选分类及其中文名）"))
            put("query", StudioCommon.prop("string", "搜索关键词（匹配名称、作者、标签），为空可按分类浏览"))
            put("category", StudioCommon.prop("string", "分类 id（可先用 action=categories 查询）"))
            put("cursor", StudioCommon.prop("string", "分页游标：只能传上一次返回的 next_cursor"))
            put("sort", StudioCommon.prop("string", "popular（默认）/ newest / name_asc"))
            put("limit", StudioCommon.prop("integer", "每页条数，默认 10，范围 1~30"))
            put("mobile_only", StudioCommon.prop("boolean", "只看支持手机端的技能，默认 false"))
        },
    ) { args ->
        val (marketId, mErr) = StudioCommon.stringField(args, "market_id"); if (mErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", mErr)
        val installedIds = withContext(Dispatchers.IO) { skillManager.listExpertSkillInfos() }.mapNotNull { it.marketId }.filter { it.isNotBlank() }.toSet()

        if (!marketId.isNullOrBlank()) {
            try {
                val detail = skillMarket.detail(marketId.trim())
                val md = detail.skillMd
                val preview = StudioCommon.clean(md.take(16000))
                return@studioTool StudioCommon.ok {
                    put("mode", "detail")
                    put("market_id", detail.id.ifBlank { marketId })
                    put("name", detail.name.text())
                    put("description", detail.description.text())
                    put("domain", detail.domain)
                    put("package_size", detail.packageSize)
                    put("has_package", detail.hasPackage)
                    put("supports_mobile", detail.supportsMobile)
                    put("is_enterprise", detail.isEnterprise)
                    put("is_installed", detail.id in installedIds || marketId in installedIds)
                    putJsonArray("tags") { detail.tags.take(20).forEach { add(it) } }
                    put("skill_md_preview", preview)
                    put("skill_md_total_chars", md.length)
                    put("skill_md_truncated", md.length > 16000)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                return@studioTool StudioCommon.fail("MARKET_ERROR", "获取市场技能详情失败：${e.message ?: e.javaClass.simpleName}", "检查网络后重试，或先用 query 搜索")
            }
        }

        val (action, aErr) = StudioCommon.stringField(args, "action"); if (aErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", aErr)
        if (action == "categories") {
            try {
                val categories = skillMarket.categories()
                return@studioTool StudioCommon.ok {
                    put("mode", "categories")
                    putJsonArray("categories") {
                        categories.forEach { c ->
                            add(kotlinx.serialization.json.buildJsonObject {
                                put("id", c.id)
                                put("label", SkillMarket.categoryLabel(c.id))
                                put("count", c.count)
                            })
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                return@studioTool StudioCommon.fail("MARKET_ERROR", "获取市场分类失败：${e.message ?: e.javaClass.simpleName}")
            }
        }

        val (query, qErr) = StudioCommon.stringField(args, "query"); if (qErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", qErr)
        val (category, cErr) = StudioCommon.stringField(args, "category"); if (cErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", cErr)
        val (cursor, c2) = StudioCommon.stringField(args, "cursor"); if (c2 != null) return@studioTool StudioCommon.fail("INVALID_PARAM", c2)
        val (sortRaw, sErr) = StudioCommon.stringField(args, "sort"); if (sErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", sErr)
        val sort = when (sortRaw?.ifBlank { "popular" } ?: "popular") {
            "popular" -> SkillMarket.Sort.POPULAR
            "newest" -> SkillMarket.Sort.NEWEST
            "name_asc", "name" -> SkillMarket.Sort.NAME
            else -> return@studioTool StudioCommon.fail("INVALID_PARAM", "sort 只能是 popular / newest / name_asc")
        }
        val (limit, lErr) = StudioCommon.intField(args, "limit", 10); if (lErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", lErr)
        val (mobileOnly, moErr) = StudioCommon.boolField(args, "mobile_only"); if (moErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", moErr)

        try {
            val page = skillMarket.search(
                query = query.orEmpty(),
                category = category?.takeIf { it.isNotBlank() },
                cursor = cursor?.takeIf { it.isNotBlank() },
                sort = sort,
                mobileOnly = mobileOnly,
                enterpriseOnly = false,
                limit = limit.coerceIn(1, 30),
            )
            StudioCommon.ok {
                put("mode", "search")
                put("total", page.total)
                putJsonArray("items") {
                    page.items.forEach { item ->
                        add(kotlinx.serialization.json.buildJsonObject {
                            put("market_id", item.id)
                            put("name", item.name.text())
                            put("description", item.description.text().take(160))
                            put("domain", item.domain)
                            put("package_size", item.packageSize)
                            put("has_package", item.hasPackage)
                            put("supports_mobile", item.supportsMobile)
                            put("is_installed", item.id in installedIds)
                        })
                    }
                }
                if (page.nextCursor != null) put("next_cursor", page.nextCursor) else put("next_cursor", "")
                put("note", "安装用 install_market_skill(market_id=...)；看 SKILL.md 原文用 search_skill_market(market_id=...)")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            StudioCommon.fail("MARKET_ERROR", "技能市场请求失败：${e.message ?: e.javaClass.simpleName}", "检查网络后可重试或稍后下拉刷新")
        }
    }

private fun installMarketSkillTool(
    skillMarket: SkillMarket,
    skillManager: SkillManager,
    settingsStore: SettingsStore,
): Tool = StudioCommon.studioTool(
    name = "install_market_skill",
    description = "从内置技能市场安装一个技能包到专家技能库（与在技能市场手动安装效果完全一致：进入已安装列表并显示中文名）。安装后默认只进入列表，可用 assign_to 指定给哪些专家（id 或名称）同时勾选上。",
    required = listOf("market_id"),
    props = {
        put("market_id", StudioCommon.prop("string", "技能市场的技能 id（通过 search_skill_market 获取）"))
        put("assign_to", StudioCommon.propStringArray("可选：安装后自动把该技能勾选给这些专家（专家 id 或专家名称）"))
    },
) { args ->
    val (marketIdRaw, mErr) = StudioCommon.stringField(args, "market_id"); if (mErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", mErr)
    val marketId = marketIdRaw.orEmpty().trim()
    if (marketId.isEmpty()) return@studioTool StudioCommon.fail("FIELD_INVALID", "market_id 不能为空")
    val (assignTo, aErr) = StudioCommon.stringArrayField(args, "assign_to"); if (aErr != null) return@studioTool StudioCommon.fail("INVALID_PARAM", aErr)

    settingsStore.awaitLoaded()
    val targetIds: List<kotlin.uuid.Uuid> = if (!assignTo.isNullOrEmpty()) {
        val (ids, err) = StudioCommon.resolveAssignTargets(settingsStore.settingsFlow.value, assignTo)
        if (ids == null) return@studioTool (err ?: StudioCommon.fail("ASSIGN_TARGET_INVALID", "assign_to 目标无效"))
        ids
    } else emptyList()

    val metaInfo: SkillMarket.Detail? = try {
        skillMarket.detail(marketId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        null
    }
    if (metaInfo != null && !metaInfo.hasPackage) {
        return@studioTool StudioCommon.fail("NO_PACKAGE", "该市场技能没有可安装的技能包（has_package=false），与技能市场界面限制一致")
    }

    val zipBytes: ByteArray = try {
        skillMarket.download(marketId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        return@studioTool StudioCommon.fail("DOWNLOAD_FAILED", "下载市场技能包失败：${e.message ?: e.javaClass.simpleName}", "检查网络后重试")
    }

    val meta = ExpertSkillMarketMeta(
        id = marketId,
        name = metaInfo?.name?.text().orEmpty(),
        description = metaInfo?.description?.text().orEmpty(),
        domain = metaInfo?.domain.orEmpty(),
    )
    installSkillZipWithAssign(
        skillManager = skillManager,
        settingsStore = settingsStore,
        zipBytes = zipBytes,
        meta = meta,
        assignTo = assignTo,
    ) {
        put("market_id", marketId)
        put("meta_source", if (metaInfo != null) "detail" else "package_fallback")
    }
}
