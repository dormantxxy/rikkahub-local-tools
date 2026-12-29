package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Analytics01
import me.rerere.hugeicons.stroke.BalanceScale
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Briefcase01
import me.rerere.hugeicons.stroke.Bug01
import me.rerere.hugeicons.stroke.Calculator01
import me.rerere.hugeicons.stroke.Chart
import me.rerere.hugeicons.stroke.ChartAnalysis
import me.rerere.hugeicons.stroke.Clipboard
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.CodeFolder
import me.rerere.hugeicons.stroke.CommandLine
import me.rerere.hugeicons.stroke.Computer
import me.rerere.hugeicons.stroke.Flash
import me.rerere.hugeicons.stroke.Flowchart01
import me.rerere.hugeicons.stroke.Globe
import me.rerere.hugeicons.stroke.GraduationCap
import me.rerere.hugeicons.stroke.Idea
import me.rerere.hugeicons.stroke.Layers01
import me.rerere.hugeicons.stroke.Megaphone01
import me.rerere.hugeicons.stroke.Note
import me.rerere.hugeicons.stroke.Palette
import me.rerere.hugeicons.stroke.PencilEdit02
import me.rerere.hugeicons.stroke.Presentation01
import me.rerere.hugeicons.stroke.Puzzle
import me.rerere.hugeicons.stroke.Shield01
import me.rerere.hugeicons.stroke.SourceCode
import me.rerere.hugeicons.stroke.Structure01
import me.rerere.hugeicons.stroke.Table01
import me.rerere.hugeicons.stroke.Target01
import me.rerere.hugeicons.stroke.Terminal
import me.rerere.hugeicons.stroke.TestTube01
import me.rerere.hugeicons.stroke.Translate
import me.rerere.hugeicons.stroke.UserCircle
import me.rerere.hugeicons.stroke.UserMultiple

/**
 * 专家 / 专家团可选的图标：存的是 [ExpertIconOption.key]，显示时再映射成矢量图。
 *
 * 用 hugeicons 线性图标而不是 emoji：尺寸、线宽、颜色都和界面统一，也能跟着主题走。
 */
data class ExpertIconOption(val key: String, val icon: ImageVector, val label: String)

val EXPERT_ICON_OPTIONS: List<ExpertIconOption> = listOf(
    ExpertIconOption("code", HugeIcons.Code, "代码"),
    ExpertIconOption("source", HugeIcons.SourceCode, "源码"),
    ExpertIconOption("folder-code", HugeIcons.CodeFolder, "工程"),
    ExpertIconOption("bug", HugeIcons.Bug01, "调试"),
    ExpertIconOption("test", HugeIcons.TestTube01, "测试"),
    ExpertIconOption("flash", HugeIcons.Flash, "性能"),
    ExpertIconOption("globe", HugeIcons.Globe, "网络"),
    ExpertIconOption("analytics", HugeIcons.Analytics01, "分析"),
    ExpertIconOption("chart", HugeIcons.Chart, "图表"),
    ExpertIconOption("chart-analysis", HugeIcons.ChartAnalysis, "数据"),
    ExpertIconOption("table", HugeIcons.Table01, "表格"),
    ExpertIconOption("target", HugeIcons.Target01, "目标"),
    ExpertIconOption("flow", HugeIcons.Flowchart01, "流程"),
    ExpertIconOption("structure", HugeIcons.Structure01, "结构"),
    ExpertIconOption("puzzle", HugeIcons.Puzzle, "方案"),
    ExpertIconOption("palette", HugeIcons.Palette, "设计"),
    ExpertIconOption("pencil", HugeIcons.PencilEdit02, "写作"),
    ExpertIconOption("translate", HugeIcons.Translate, "翻译"),
    ExpertIconOption("megaphone", HugeIcons.Megaphone01, "运营"),
    ExpertIconOption("scale", HugeIcons.BalanceScale, "法务"),
    ExpertIconOption("calculator", HugeIcons.Calculator01, "财务"),
    ExpertIconOption("graduate", HugeIcons.GraduationCap, "学习"),
    ExpertIconOption("book", HugeIcons.BookOpen01, "阅读"),
    ExpertIconOption("briefcase", HugeIcons.Briefcase01, "求职"),
    ExpertIconOption("presentation", HugeIcons.Presentation01, "演示"),
    ExpertIconOption("shield", HugeIcons.Shield01, "安全"),
    ExpertIconOption("note", HugeIcons.Note, "记录"),
    ExpertIconOption("clipboard", HugeIcons.Clipboard, "纪要"),
    ExpertIconOption("terminal", HugeIcons.Terminal, "终端"),
    ExpertIconOption("command", HugeIcons.CommandLine, "脚本"),
    ExpertIconOption("computer", HugeIcons.Computer, "设备"),
    ExpertIconOption("layers", HugeIcons.Layers01, "分层"),
    ExpertIconOption("idea", HugeIcons.Idea, "创意"),
    ExpertIconOption("users", HugeIcons.UserMultiple, "团队"),
)

private val EXPERT_ICON_COLORS: List<Color> = listOf(
    Color(0xFF4F6BED),
    Color(0xFF12A594),
    Color(0xFFE0821F),
    Color(0xFFD6457B),
    Color(0xFF2E9E5B),
    Color(0xFF8E5BE8),
    Color(0xFF3D8BD9),
    Color(0xFFB07C1E),
)

fun expertIconVector(key: String): ImageVector =
    EXPERT_ICON_OPTIONS.firstOrNull { it.key == key || it.label == key }?.icon ?: HugeIcons.UserCircle

/** 同一个 key 永远同一个颜色，专家在列表、chip、工具结果里颜色一致 */
fun expertIconColor(key: String): Color =
    EXPERT_ICON_COLORS[(key.hashCode() and Int.MAX_VALUE) % EXPERT_ICON_COLORS.size]

/**
 * 圆形彩色底 + 线性图标，专家 / 专家团统一用这个头像。
 */
fun isExpertImageIcon(icon: String): Boolean =
    icon.startsWith("http://", ignoreCase = true) || icon.startsWith("https://", ignoreCase = true) || icon.startsWith("/")

@Composable
fun ExpertIconBadge(
    icon: String,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    val trimmed = icon.trim()
    val tint = expertIconColor(if (isExpertImageIcon(trimmed)) "code" else trimmed)
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = tint.copy(alpha = 0.16f),
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = expertIconVector(if (isExpertImageIcon(trimmed)) "" else trimmed),
                contentDescription = if (isExpertImageIcon(trimmed)) null else contentDescription,
                tint = tint,
                modifier = Modifier.fillMaxSize(0.62f),
            )
            if (isExpertImageIcon(trimmed)) {
                // 网络图片或本地文件头像叠在默认圆底图标上方：加载成功完全盖住，失败露出底图兜底
                AsyncImage(
                    model = trimmed,
                    contentDescription = contentDescription,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(CircleShape),
                )
            }
        }
    }
}
