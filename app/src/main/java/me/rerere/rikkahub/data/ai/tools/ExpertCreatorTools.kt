package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillMarket
import okhttp3.OkHttpClient

/**
 * 「让模型创建专家 / AI 生成」开启时注册的全套工具（共 14 个）：
 * - 专家与团管理（6）：list_expert_studio / create_expert / update_expert / delete_expert / save_expert_team / delete_expert_team
 * - 市场技能查找与安装（2）：search_skill_market / install_market_skill
 * - 网络与工作区安装（3）：install_skill_from_url / install_skill_from_path / create_skill_from_content
 * - 已安装技能维护（3）：read_expert_skill / edit_expert_skill / uninstall_expert_skill
 *
 * 只写进设置与专家技能库，不自动选中参与当前对话；未开启时不会调用本函数。
 */
internal fun buildExpertCreatorTools(
    settingsStore: SettingsStore,
    skillManager: SkillManager,
    skillMarket: SkillMarket,
    httpClient: OkHttpClient,
    workDirProvider: () -> String?,
): List<Tool> =
    buildExpertManageTools(settingsStore, skillManager) +
        buildSkillMarketStudioTools(skillMarket, skillManager, settingsStore) +
        buildSkillNetworkStudioTools(skillManager, httpClient, settingsStore, workDirProvider) +
        buildSkillMaintenanceStudioTools(skillManager, settingsStore)
