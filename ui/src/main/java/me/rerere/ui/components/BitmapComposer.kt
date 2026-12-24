package me.rerere.ui.components

import android.app.Activity
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.drawToBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.roundToInt

// 导出图片高度上限：长对话整段导出会产生几十 MB 的位图，太低会截断、太高会 OOM/卡死
private val MAX_HEIGHT = 4000.dp
private val MAX_WIDTH = 10000.dp

val LocalExportContext = staticCompositionLocalOf { false }

/**
 * Draws an arbitrary composable into a bitmap
 * mainScope has to be Dispatcher.Main because it has to perform
 * layout and measurement calculations on the UI thread.
 */
class BitmapComposer(private val mainScope: CoroutineScope) {
    /**
     * Renders an arbitrary Composable View into a Bitmap.
     *
     * @param activity The host activity that is needed to attach the composable content to the view hierarchy.
     * @param width Optional width of the bitmap in device-independent pixels. Try to provide
     * a width or height value for better results.
     * @param height Optional height of the bitmap in device-independent pixels. Try to provide
     * a width or height value for better results.
     * @param screenDensity screen density to interpret the width and height.
     * @param content An arbitrary composable content to render.
     * @return A Bitmap representing the rendered Composable content.
     */
    suspend fun composableToBitmap(
        activity: Activity,
        width: Dp? = null,
        height: Dp? = null,
        screenDensity: Density,
        content: @Composable () -> Unit
    ): Bitmap = suspendCancellableCoroutine { continuation ->
        val handler = Handler(Looper.getMainLooper())
        mainScope.launch {
            var container: FrameLayout? = null
            var decorView: ViewGroup? = null
            // 主线程的绘制回调和取消回调可能在不同线程先后到达，只认第一个
            val finished = AtomicBoolean(false)

            fun cleanup() {
                container?.let { view -> decorView?.removeView(view) }
                container = null
            }

            fun finish(block: () -> Unit) {
                if (!finished.compareAndSet(false, true)) return
                cleanup()
                runCatching(block).onFailure { continuation.resumeWith(Result.failure(it)) }
            }

            try {
                val contentWidthInPixels = (screenDensity.density * (width ?: MAX_WIDTH).value).roundToInt()
                val contentHeightInPixels = (screenDensity.density * (height ?: MAX_HEIGHT).value).roundToInt()
                val totalPixels = contentWidthInPixels.toLong() * contentHeightInPixels
                // 单张位图控制在 ~40M 像素以内，避免低内存设备直接 OOM 或主线程长时间卡死
                require(totalPixels in 1L..40_000_000L) {
                    "导出图片过大（${contentWidthInPixels}x${contentHeightInPixels}），请减少选中的消息"
                }

                val composeViewContainer = FrameLayout(activity).apply {
                    layoutParams = ViewGroup.LayoutParams(contentWidthInPixels, contentHeightInPixels)
                    visibility = View.INVISIBLE
                }
                container = composeViewContainer
                val composeView = ComposeView(activity).apply {
                    setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                    setContent {
                        CompositionLocalProvider(LocalExportContext provides true) {
                            content()
                        }
                    }
                }
                // 高度用 WRAP_CONTENT，让 ComposeView 按内容测量；MATCH_PARENT 会在 AT_MOST 下直接撑满上限
                composeViewContainer.addView(
                    composeView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
                decorView = activity.window.decorView as ViewGroup
                decorView.addView(composeViewContainer)

                continuation.invokeOnCancellation {
                    if (finished.compareAndSet(false, true)) {
                        handler.post { cleanup() }
                    }
                }

                val widthMode = if (width == null) View.MeasureSpec.AT_MOST else View.MeasureSpec.EXACTLY
                val heightMode = if (height == null) View.MeasureSpec.AT_MOST else View.MeasureSpec.EXACTLY

                handler.post {
                    if (finished.get()) return@post
                    try {
                        composeViewContainer.measure(
                            View.MeasureSpec.makeMeasureSpec(contentWidthInPixels, widthMode),
                            View.MeasureSpec.makeMeasureSpec(contentHeightInPixels, heightMode),
                        )
                        composeViewContainer.layout(0, 0, contentWidthInPixels, contentHeightInPixels)

                        // 等 Compose 完成首帧和异步内容（图片/字体）渲染后再截图
                        handler.postDelayed({
                            if (finished.get()) return@postDelayed
                            try {
                                composeViewContainer.measure(
                                    View.MeasureSpec.makeMeasureSpec(contentWidthInPixels, widthMode),
                                    View.MeasureSpec.makeMeasureSpec(contentHeightInPixels, heightMode),
                                )
                                val actualWidth = composeViewContainer.measuredWidth
                                val actualHeight = composeViewContainer.measuredHeight
                                // AT_MOST 被撑满说明内容超过高度上限，截出来会缺一截，直接报错让用户减少选中消息
                                if (height == null && actualHeight >= contentHeightInPixels) {
                                    throw IllegalArgumentException("对话内容过长，无法导出为一张图片，请减少选中的消息")
                                }
                                composeViewContainer.layout(0, 0, actualWidth, actualHeight)
                                val bitmap = composeView.drawToBitmap()
                                finish { continuation.resume(bitmap) }
                            } catch (e: Throwable) {
                                finish { continuation.resumeWith(Result.failure(e)) }
                            }
                        }, 150)
                    } catch (e: Throwable) {
                        finish { continuation.resumeWith(Result.failure(e)) }
                    }
                }
            } catch (e: Throwable) {
                finish { continuation.resumeWith(Result.failure(e)) }
            }
        }
    }
}
