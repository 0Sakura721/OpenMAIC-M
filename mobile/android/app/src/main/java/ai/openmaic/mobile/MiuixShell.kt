package ai.openmaic.mobile

import android.content.Context
import android.view.View
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

/**
 * The native shell home, drawn with Miuix.
 *
 * It sits *above* the WebView in the same activity (see [MainActivity]), and
 * switching to the web is only a visibility change: the WebView keeps its
 * process, its JavaScript context and its scroll position, so a course picks up
 * exactly where it was.
 *
 * A host object rather than a View subclass: `ComposeView` is final, and this
 * also keeps the mutable UI state ([updateStatus]) out of the view hierarchy,
 * where the activity can hold a plain reference to it.
 *
 * Scope note: this is P0 — the shell exists and the two surfaces switch. The
 * cards show the boot phase that the Java side already produces; anything that
 * would need a new bridge (recent courses, settings) is deliberately absent
 * rather than faked.
 */
class MiuixShellHost(context: Context) {

    /** Phase text from NodeRuntime, e.g. "首次启动：正在解压运行时…". */
    private var statusText by mutableStateOf("正在准备…")
    private var ready by mutableStateOf(false)

    /** Invoked when the user asks for the web surface. Set by the activity. */
    var onOpenWeb: Runnable? = null

    val view: ComposeView = ComposeView(context).apply {
        setContent {
            MiuixHome(
                status = statusText,
                ready = ready,
                onOpenWeb = { onOpenWeb?.run() },
            )
        }
    }

    /**
     * Called from the UI thread whenever the runtime reports progress or
     * finishes booting. These are snapshot-state writes, so Compose recomposes
     * the status card and nothing else.
     */
    fun updateStatus(text: String, isReady: Boolean) {
        statusText = text
        ready = isReady
    }

    /** Show or hide the shell without tearing down its composition. */
    fun setVisible(visible: Boolean) {
        view.visibility = if (visible) View.VISIBLE else View.GONE
    }
}

@Composable
private fun MiuixHome(
    status: String,
    ready: Boolean,
    onOpenWeb: () -> Unit,
) {
    val colors = lightColorScheme()

    MiuixTheme(colors = colors) {
        Scaffold(
            topBar = {
                SmallTopAppBar(
                    title = "OpenMAIC",
                    actions = {
                        // A text action rather than a Button: Miuix buttons have
                        // a 48dp minimum height and would set the app bar's
                        // height, not sit inside it.
                        Text(
                            text = "网页版",
                            style = MiuixTheme.textStyles.button,
                            color = colors.primary,
                            modifier = Modifier
                                .clickable(onClick = onOpenWeb)
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    },
                )
            },
            containerColor = colors.background,
            // The activity already pads its root for the display cutout; letting
            // Scaffold add system-bar insets as well would double the gap.
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
        ) { padding ->
            Column(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                StatusCard(status = status, ready = ready)
                ContinueCard(onOpenWeb = onOpenWeb)
                Text(
                    text = "课程、生成与导入都在网页版中完成；这里的首页只负责进入和状态。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onBackgroundVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun StatusCard(status: String, ready: Boolean) {
    val colors = MiuixTheme.colorScheme
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(
                modifier = Modifier
                    .size(8.dp)
                    .background(
                        color = if (ready) Color(0xFF34C759) else Color(0xFFFFB020),
                        shape = CircleShape,
                    ),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = if (ready) "本地服务已就绪" else "本地服务启动中",
                style = MiuixTheme.textStyles.headline1,
                color = colors.onSurface,
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = status,
            style = MiuixTheme.textStyles.body1,
            color = colors.onSurfaceVariantSummary,
        )
    }
}

@Composable
private fun ContinueCard(onOpenWeb: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        onClick = onOpenWeb,
    ) {
        Text(
            text = "继续学习",
            style = MiuixTheme.textStyles.headline1,
            color = colors.onSurface,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "打开网页版，回到上次的课程与对话。",
            style = MiuixTheme.textStyles.body1,
            color = colors.onSurfaceVariantSummary,
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = "进入 ›",
            style = MiuixTheme.textStyles.button,
            color = colors.primary,
        )
    }
}
