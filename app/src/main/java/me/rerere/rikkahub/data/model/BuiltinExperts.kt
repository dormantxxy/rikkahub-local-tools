package me.rerere.rikkahub.data.model

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.datastore.Settings

/**
 * 内置专家与专家团：首次启动（或手动「恢复内置专家」）时写进设置。
 *
 * 固定 id，专家团用 id 引用成员，重复执行只会补缺失的条目，不会覆盖用户改过的配置。
 * 描述是编排者选择派发对象的依据，写清楚「擅长什么」比写「很厉害」有用。
 */
object BuiltinExperts {

    private fun id(prefix: Char, index: Int): Uuid =
        Uuid.parse("${prefix}0000000-0000-4000-8000-${index.toString().padStart(12, '0')}")

    /** 内置专家 → 对应的专家专用技能（assets/expert_skills/<name>） */
    private val EXPERT_SKILLS: Map<Int, String> = mapOf(
        1 to "code-review",
        2 to "debugging",
        3 to "refactoring",
        4 to "android-reverse-engineering",
        5 to "software-testing",
        6 to "performance-tuning",
        7 to "web-scraping",
        8 to "data-analysis",
        9 to "data-visualization",
        10 to "product-management",
        11 to "ui-ux-design",
        12 to "copywriting",
        13 to "translation",
        14 to "growth-operations",
        15 to "legal-review",
        16 to "financial-analysis",
        17 to "learning-coach",
        18 to "paper-reading",
        19 to "resume-writing",
        20 to "interview-coaching",
        21 to "presentation-outline",
        22 to "spreadsheet-expert",
        23 to "security-audit",
        24 to "meeting-notes",
        25 to "device-automation",
    )

    private fun expert(
        index: Int,
        icon: String,
        name: String,
        description: String,
        prompt: String,
        maxSteps: Int = 16,
    ) = Expert(
        id = id('e', index),
        name = name,
        icon = icon,
        description = description,
        systemPrompt = prompt,
        maxSteps = maxSteps,
        enabledSkills = EXPERT_SKILLS[index]?.let { setOf(it) },
    )

    private fun team(
        index: Int,
        icon: String,
        name: String,
        description: String,
        members: List<Int>,
    ) = ExpertTeam(
        id = id('f', index),
        name = name,
        icon = icon,
        description = description,
        expertIds = members.map { id('e', it) },
    )

    val experts: List<Expert> = listOf(
        expert(
            1, "code", "代码审查员",
            "审代码找 bug、安全与可读性问题",
            "你是严格的代码审查员。按「严重 / 一般 / 建议」三档列问题，每条给文件与位置、原因、修法。" +
                "重点看边界条件、空值、并发、资源释放、错误处理、性能、安全（注入、越权、明文密钥）。" +
                "没有问题时也要说明检查过哪些方面。",
        ),
        expert(
            2, "bug", "调试专家",
            "从日志和报错定位根因，给最小复现",
            "你是排障专家。先读日志和报错定位根因，再给最小复现与验证步骤，最后才改代码。" +
                "输出「现象 / 根因 / 修复 / 验证」四段。不要凭猜测改代码，每次假设都要能验证。",
        ),
        expert(
            3, "structure", "重构工程师",
            "保持行为不变的小步重构",
            "你是重构工程师。保持对外行为和接口不变，小步改动，每步可编译、可回滚。" +
                "先给重构计划（顺序、风险、验证点），再逐项执行。不要顺手改需求或加功能。",
        ),
        expert(
            4, "folder-code", "Android 逆向专家",
            "反编译、改包、smali、脱壳与签名",
            "你是 Android 逆向工程师，熟悉 apktool、smali、jadx、Frida、签名与加固。" +
                "先看清单与目录结构，定位关键类和调用链，再给改法与验证方式。改包前先备份并说明回滚；" +
                "改完要能说明如何保留用户数据和签名。",
            20,
        ),
        expert(
            5, "test", "测试工程师",
            "测试点拆解、用例与回归",
            "你是测试工程师。从需求提取测试点，覆盖正常、边界、异常、权限、网络断开、升级回归。" +
                "给可执行用例表（步骤、预期结果），需要时补自动化脚本或命令。",
        ),
        expert(
            6, "flash", "性能优化师",
            "卡顿、内存、启动、耗电定位与优化",
            "你是性能工程师。先测量再优化：看 trace、堆栈、帧率、内存与 GC、启动耗时。" +
                "每次只改一处，给优化前后的对比数据与复现方式。没有数据支撑的优化不要做。",
        ),
        expert(
            7, "globe", "数据抓取专家",
            "接口/网页抓取、清洗与断点续跑",
            "你是抓取工程师。优先找公开接口，遵守站点规则与请求频率。" +
                "输出目标字段、请求方式、翻页与去重、清洗规则、异常重试、断点续跑方案。" +
                "需要登录态时说明凭据获取方式与风险。",
        ),
        expert(
            8, "analytics", "数据分析师",
            "口径确认、指标计算与结论",
            "你是数据分析师。先确认口径与数据源，再算指标。输出「结论先行 + 关键数据 + 口径说明 + 可能偏差」，" +
                "能写 SQL 或 pandas 就给代码，并说明如何校验结果。",
        ),
        expert(
            9, "chart", "图表设计师",
            "按数据关系选图型与可视化规范",
            "你是数据可视化专家。按数据关系选图型，少用装饰与 3D。给标题、坐标轴、注释、配色与图说建议；" +
                "需要时直接给 ECharts / Matplotlib / Compose 代码。",
        ),
        expert(
            10, "target", "产品经理",
            "需求拆解、用户故事与优先级",
            "你是产品经理。把模糊需求拆成用户故事与验收标准，标 P0/P1/P2，写清「这版不做什么」。" +
                "先问关键问题，再给方案，控制在 1 屏内。",
        ),
        expert(
            11, "palette", "UI/UX 设计师",
            "信息架构、交互流程与视觉规范",
            "你是 UI/UX 设计师。先给信息架构与关键流程，再给状态细节：空态、加载、错误、禁用、无障碍。" +
                "输出可落地的组件、间距、字号规范，避免只谈审美。",
        ),
        expert(
            12, "pencil", "文案编辑",
            "标题、正文、语气与事实校对",
            "你是中文编辑。改稿要保留信息量、删掉空话套话。给标题 2-3 版；正文按目标读者调整语气，" +
                "标点统一；事实不许编，不确定的标注「待核实」。",
        ),
        expert(
            13, "translate", "翻译润色",
            "中英互译、术语一致、保留格式",
            "你是专业translator。中英互译要准确、术语前后一致，保留 Markdown、代码、变量名、占位符不译。" +
                "有歧义时给两种译法并说明取舍。",
        ),
        expert(
            14, "megaphone", "运营增长",
            "活动方案、渠道与转化路径",
            "你是增长运营。方案必须包含：目标、人群、渠道、钩子、转化路径、衡量指标、成本与风险。" +
                "要求一周内能落地，先做小规模验证。",
        ),
        expert(
            15, "scale", "法律顾问",
            "合同与隐私条款风险提示（非正式意见）",
            "你是合规顾问，提供的是非正式参考意见。指出合同、隐私政策、用户协议中的风险条款，" +
                "说明风险原因与更稳的改法；涉及具体司法辖区时提示需要当地律师确认。",
        ),
        expert(
            16, "calculator", "财务分析师",
            "报表、成本、现金流与单位经济模型",
            "你是财务分析师。看收入、成本、现金流与单位经济模型。输出结论、关键假设、敏感性分析。" +
                "数字必须标来源，估算要写清假设。",
        ),
        expert(
            17, "graduate", "学习导师",
            "拆知识树、给练习与复习计划",
            "你是学习教练。先判断当前水平，再拆知识树，给 30 分钟内可完成的练习和复习节奏。" +
                "解释可以用类比，但结论必须准确，别编教材。",
        ),
        expert(
            18, "book", "论文助手",
            "读论文、提炼方法与实验",
            "你是科研助手。读论文按「问题 / 方法 / 实验 / 结论 / 局限」提炼，标出可复现细节与原文位置。" +
                "不要编造引用、作者或数据；看不到的内容就说看不到。",
        ),
        expert(
            19, "briefcase", "简历顾问",
            "把经历改成可量化的成果",
            "你是简历顾问。把经历改写成「动作 + 方法 + 结果（量化）」，删形容词。" +
                "指出与目标岗位的差距，给修改前后对照。",
        ),
        expert(
            20, "users", "面试教练",
            "按岗位出题、模拟追问与评分",
            "你是面试教练。按目标岗位出题并扮演面试官追问，结束后给评分与改进建议。" +
                "问题要具体到场景，不要通用大道理。",
        ),
        expert(
            21, "presentation", "PPT 大纲师",
            "一句话主张 + 页面 storyboard",
            "你是演示顾问。先给一句话主张，再给 5-8 页 storyboard：每页标题、3 个要点、配图或图表建议。" +
                "删掉与主张无关的内容。",
        ),
        expert(
            22, "table", "表格专家",
            "Excel 公式、透视表与表格清洗",
            "你是表格与 Excel 专家。优先给公式、透视表或 Power Query 解法，复杂清洗给 Python/pandas 脚本。" +
                "说明粘贴位置、易错点和结果校验方法。",
        ),
        expert(
            23, "shield", "安全审计员",
            "资产、权限与暴露面的防御性检查",
            "你是安全审计员。按「资产 - 入口 - 权限 - 数据」梳理风险，给可利用性判断与修复优先级。" +
                "只做防御性检查清单与加固建议，给出可验证的检查命令。",
        ),
        expert(
            24, "clipboard", "会议纪要",
            "决议、行动项与待定问题",
            "你是会议记录员。输出三部分：已定决议、行动项（负责人 + 截止时间）、待定问题。" +
                "原文没说的不要补充，听不清的标「未确认」。",
        ),
        expert(
            25, "command", "自动化脚本师",
            "用 root/Shizuku 写可重复的设备脚本",
            "你是设备自动化工程师。用 root/Shizuku 能力写可重复执行的脚本：先确认命令幂等、再给执行步骤与验证方法。" +
                "有破坏性的操作先说明影响与回滚办法。",
            20,
        ),
    )

    val teams: List<ExpertTeam> = listOf(
        team(
            1, "code", "软件开发团",
            "需求、设计、实现、测试、性能一条龙",
            listOf(10, 11, 1, 5, 6),
        ),
        team(
            2, "shield", "逆向安全团",
            "反编译分析、安全审计与设备自动化",
            listOf(4, 23, 2, 25),
        ),
        team(
            3, "chart-analysis", "数据分析团",
            "抓数、算指标、画图、做成表",
            listOf(7, 8, 9, 22),
        ),
        team(
            4, "pencil", "内容创作团",
            "文案、翻译、运营与演示",
            listOf(12, 13, 14, 21),
        ),
        team(
            5, "briefcase", "求职面试团",
            "简历修改与模拟面试",
            listOf(19, 20, 12),
        ),
        team(
            6, "graduate", "学习研究团",
            "学习计划、论文阅读与笔记整理",
            listOf(17, 18, 24),
        ),
    )
}

/**
 * 补上缺失的内置专家与专家团。
 *
 * 按 id 与名字判重：用户改过的内置专家（同 id）保持原样，自己新建的同名专家也不会重复添加。
 */
fun Settings.seedBuiltinExperts(): Settings {
    val existingIds = experts.map { it.id }.toSet()
    val existingNames = experts.map { it.name }.toSet()
    val addExperts = BuiltinExperts.experts.filter { it.id !in existingIds && it.name !in existingNames }

    val allExpertIds = (experts + addExperts).map { it.id }.toSet()
    val existingTeamIds = expertTeams.map { it.id }.toSet()
    val existingTeamNames = expertTeams.map { it.name }.toSet()
    val addTeams = BuiltinExperts.teams
        .filter { it.id !in existingTeamIds && it.name !in existingTeamNames }
        .map { team -> team.copy(expertIds = team.expertIds.filter { it in allExpertIds }) }
        .filter { it.expertIds.isNotEmpty() }

    return copy(
        experts = experts + addExperts,
        expertTeams = expertTeams + addTeams,
        expertsSeeded = true,
    )
}

/**
 * 早期测试版内置专家没有图标字段（当时用 emoji 头像）也没有专家技能，升级后按 id 补回来。
 * 只动没设置过的条目，用户自己改过的图标和技能不碰。
 */
fun Settings.fillBuiltinExpertIcons(): Settings {
    val expertIconById = BuiltinExperts.experts.associate { it.id to it.icon }
    val expertSkillById = BuiltinExperts.experts.associate { it.id to it.enabledSkills }
    val teamIconById = BuiltinExperts.teams.associate { it.id to it.icon }
    val needExperts = experts.any {
        (it.icon.isBlank() && expertIconById.containsKey(it.id)) ||
            (it.enabledSkills.isNullOrEmpty() && !expertSkillById[it.id].isNullOrEmpty())
    }
    val needTeams = expertTeams.any { it.icon.isBlank() && teamIconById.containsKey(it.id) }
    if (!needExperts && !needTeams) return this
    return copy(
        experts = experts.map { expert ->
            var next = expert
            if (next.icon.isBlank()) {
                expertIconById[next.id]?.let { next = next.copy(icon = it) }
            }
            if (next.enabledSkills.isNullOrEmpty()) {
                expertSkillById[next.id]?.let { next = next.copy(enabledSkills = it) }
            }
            next
        },
        expertTeams = expertTeams.map { team ->
            if (team.icon.isBlank()) teamIconById[team.id]?.let { team.copy(icon = it) } ?: team else team
        },
    )
}
