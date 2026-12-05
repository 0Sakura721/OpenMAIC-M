package ai.openmaic.mobile

import android.content.Context
import android.text.format.DateUtils
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

/**
 * One course as the shell shows it.
 *
 * A flat projection of `DocumentSummary` — id, name, scene count, last
 * modified — not the whole document. The shell lists courses; it never edits
 * them, so anything else would be dead weight carried across the bridge.
 */
data class CourseRow(
    val id: String,
    val title: String,
    val meta: String,
)

/** Java-friendly callback: the activity opens the course in the WebView. */
fun interface CourseListener {
    fun onCourse(courseId: String)
}

/**
 * The native shell home, drawn with Miuix.
 *
 * It sits *above* the WebView in the same activity (see [MainActivity]), and
 * switching to the web is only a visibility change: the WebView keeps its
 * process, its JavaScript context and its scroll position, so a course picks up
 * exactly where it was.
 *
 * What lives here is the *library*: the course list, the runtime's state, and
 * the way in. Generation, the canvas and playback stay in the web app — the
 * same split dsh-Go makes: the shell is fast and native, the workspace is the
 * full editor.
 */
class MiuixShellHost(context: Context) {

    /** Phase text from NodeRuntime, e.g. "首次启动：正在解压运行时…". */
    private var statusText by mutableStateOf("正在准备…")
    private var ready by mutableStateOf(false)

    private var courses by mutableStateOf<List<CourseRow>>(emptyList())
    /** Distinguishes "no courses yet" from "not asked yet". */
    private var coursesLoaded by mutableStateOf(false)

    /** Invoked when the user asks for the web surface. Set by the activity. */
    var onOpenWeb: Runnable? = null

    /** Invoked when a course card is tapped. Set by the activity. */
    var onOpenCourse: CourseListener? = null

    val view: ComposeView = ComposeView(context).apply {
        setContent {
            MiuixHome(
                status = statusText,
                ready = ready,
                courses = courses,
                coursesLoaded = coursesLoaded,
                onOpenWeb = { onOpenWeb?.run() },
                onOpenCourse = { id -> onOpenCourse?.onCourse(id) },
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

    /**
     * Receive `GET /api/stages` verbatim.
     *
     * The page does the request, not this app: the owner cookie is HttpOnly, so
     * `CookieManager.getCookie()` cannot see it and an HTTP client here would
     * come back with an empty library. The WebView's own fetch runs with the
     * cookie the page already holds.
     */
    fun onCoursesJson(json: String) {
        courses = parseCourses(json)
        coursesLoaded = true
    }

    /** Show or hide the shell without tearing down its composition. */
    fun setVisible(visible: Boolean) {
        view.visibility = if (visible) View.VISIBLE else View.GONE
    }
}

/**
 * `{"stages":[{id,name,sceneCount,updatedAt,...}]}` → rows, in the order the
 * server returned them (it is the library's own recency order).
 *
 * Malformed input yields an empty list rather than throwing across the bridge:
 * an exception in a `@JavascriptInterface` method is an app crash on a binder
 * thread, and the worst outcome here should be an empty library.
 */
private fun parseCourses(json: String): List<CourseRow> = try {
    val stages = JSONObject(json).optJSONArray("stages")
    if (stages == null) {
        emptyList()
    } else {
        (0 until stages.length()).mapNotNull { index ->
            val stage = stages.optJSONObject(index) ?: return@mapNotNull null
            val id = stage.optString("id")
            if (id.isEmpty()) return@mapNotNull null
            val scenes = stage.optInt("sceneCount", 0)
            val updatedAt = stage.optLong("updatedAt", 0L)
            val parts = buildList {
                if (scenes > 0) add("$scenes 个场景")
                if (updatedAt > 0) {
                    add(
                        DateUtils.getRelativeTimeSpanString(
                            updatedAt,
                            System.currentTimeMillis(),
                            DateUtils.MINUTE_IN_MILLIS,
                        ).toString(),
                    )
                }
            }
            CourseRow(
                id = id,
                title = stage.optString("name").ifEmpty { "未命名课程" },
                meta = parts.joinToString(" · ").ifEmpty { "尚未生成内容" },
            )
        }
    }
} catch (_: Exception) {
    emptyList()
}

@Composable
private fun MiuixHome(
    status: String,
    ready: Boolean,
    courses: List<CourseRow>,
    coursesLoaded: Boolean,
    onOpenWeb: () -> Unit,
    onOpenCourse: (String) -> Unit,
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
            LazyColumn(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { StatusCard(status = status, ready = ready) }

                item {
                    Text(
                        text = "我的课程",
                        style = MiuixTheme.textStyles.headline2,
                        color = colors.onBackground,
                        modifier = Modifier.padding(start = 4.dp, top = 4.dp),
                    )
                }

                if (courses.isEmpty()) {
                    item {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = if (coursesLoaded) "还没有课程" else "正在读取课程…",
                                style = MiuixTheme.textStyles.headline1,
                                color = colors.onSurface,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "课程在网页版里生成；生成后会自动出现在这里。",
                                style = MiuixTheme.textStyles.body1,
                                color = colors.onSurfaceVariantSummary,
                            )
                            if (coursesLoaded) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = "去生成第一堂课 ›",
                                    style = MiuixTheme.textStyles.button,
                                    color = colors.primary,
                                    modifier = Modifier.clickable(onClick = onOpenWeb),
                                )
                            }
                        }
                    }
                } else {
                    items(courses, key = { it.id }) { course ->
                        CourseCard(course = course, onClick = { onOpenCourse(course.id) })
                    }
                }

                item {
                    Text(
                        text = "列表来自本地服务，与网页版是同一份数据。生成与编辑在网页版中完成。",
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onBackgroundVariant,
                        modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
                    )
                }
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
private fun CourseCard(course: CourseRow, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick,
    ) {
        Text(
            text = course.title,
            style = MiuixTheme.textStyles.headline1,
            color = colors.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = course.meta,
            style = MiuixTheme.textStyles.footnote1,
            color = colors.onSurfaceVariantSummary,
        )
    }
}
