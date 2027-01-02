@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.yaqmc.android.nativeui

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.yaqmc.android.R

internal fun String.decodeCommentText(): String {
    if ('\\' !in this) return this
    val chars = toCharArray()
    val out = StringBuilder(length)
    var index = 0
    while (index < chars.size) {
        val ch = chars[index]
        if (ch != '\\') { out.append(ch); index++; continue }
        when (chars.getOrNull(index + 1)) {
            'n' -> { out.append('\n'); index += 2 }
            'r' -> {
                val paired = chars.getOrNull(index + 2) == '\\' && chars.getOrNull(index + 3) == 'n'
                out.append('\n'); index += if (paired) 4 else 2
            }
            't' -> { out.append('\t'); index += 2 }
            '\\' -> { out.append('\\'); index += 2 }
            else -> { out.append('\\'); index++ }
        }
    }
    return out.toString()
}

private val LOGIN_ERRORS = setOf("authentication-expired", "authorization-rejected")

private fun commentFailure(error: Throwable, fallback: Int): NativeText =
    NativeText(if (error is CoreFailure && error.code in LOGIN_ERRORS) R.string.native_comments_login_required else fallback)

@Immutable
private data class CommentUi(
    val id: String,
    val author: String,
    val avatarUrl: String,
    val content: String,
    val timeMs: Long?,
    val location: String?,
    val liked: Boolean,
    val likedCount: Long,
    val replyCount: Long,
    val replyToAuthor: String?,
    val replyToContent: String?,
) {
    fun withLike(liked: Boolean): CommentUi {
        val nextCount = likedCount + when {
            this.liked == liked -> 0L
            liked -> 1L
            else -> -1L
        }
        return copy(liked = liked, likedCount = nextCount.coerceAtLeast(0L))
    }

    companion object {
        fun parse(value: JSONObject): CommentUi {
            val quote = value.optJSONObject("replyTo")
            return CommentUi(
                id = value.text("id"),
                author = value.text("author"),
                avatarUrl = value.text("avatarUrl"),
                content = value.text("content").decodeCommentText(),
                timeMs = value.optLong("timeMs").takeIf { it > 0 },
                location = value.text("location").takeIf(String::isNotBlank),
                liked = value.optBoolean("isLiked"),
                likedCount = value.optLong("likedCount"),
                replyCount = value.optLong("replyCount"),
                replyToAuthor = quote?.text("author"),
                replyToContent = quote?.text("content")?.decodeCommentText(),
            )
        }
    }
}

private fun commentScope(route: NativeRoute, requestId: String? = null) =
    JSONObject().put("providerId", route.providerId).put("profileId", route.profileId).apply {
        if (requestId != null) put("requestId", requestId)
    }

private suspend fun requestLike(model: NativeViewModel, route: NativeRoute, comment: CommentUi): CommentUi {
    val request = JSONObject().put("songId", route.id).put("commentId", comment.id)
        .put("liked", !comment.liked)
    val result = model.core.objectResult("provider_set_comment_liked", commentScope(route).put("request", request))
    return comment.withLike(result.optBoolean("liked", !comment.liked))
}

private suspend fun requestComments(
    model: NativeViewModel,
    route: NativeRoute,
    sort: String,
    cursor: String?,
    parentId: String?,
    requestId: String,
): JSONObject {
    val request = JSONObject().put("songId", route.id).put("sort", sort).put("limit", 20)
        .put("cursor", cursor ?: JSONObject.NULL).put("parentId", parentId ?: JSONObject.NULL)
    return model.core.objectResult("provider_comments", commentScope(route, requestId).put("request", request))
}

/** Comment pages use the provider/profile and opaque cursor supplied by Core. */
@Composable
internal fun NativeComments(model: NativeViewModel, route: NativeRoute) {
    val scope = rememberCoroutineScope()
    var sort by remember(route) { mutableStateOf("hot") }
    var page by remember(route, sort) { mutableStateOf<JSONObject?>(null) }
    var rows by remember(route, sort) { mutableStateOf(emptyList<CommentUi>()) }
    var cursor by remember(route, sort) { mutableStateOf<String?>(null) }
    var revision by remember(route, sort) { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<NativeText?>(null) }
    var actionError by remember { mutableStateOf<NativeText?>(null) }
    var activeRequest by remember { mutableStateOf("") }
    var draft by rememberSaveable(route) { mutableStateOf("") }
    var replyTarget by remember(route) { mutableStateOf<CommentUi?>(null) }
    var sending by remember { mutableStateOf(false) }
    var composerError by remember { mutableStateOf<NativeText?>(null) }
    var repliesRevision by remember(route) { mutableIntStateOf(0) }
    var expandedIds by remember(route) { mutableStateOf(setOf<String>()) }
    val listState = rememberLazyListState()

    LaunchedEffect(route, sort, revision) {
        val requestId = UUID.randomUUID().toString()
        activeRequest = requestId
        val appending = cursor != null
        if (appending) loadingMore = true else loading = true
        error = null
        try {
            val result = requestComments(model, route, sort, cursor, parentId = null, requestId = requestId)
            val parsed = result.optJSONArray("items").objects().map(CommentUi::parse)
            rows = (if (!appending) emptyList() else rows).plus(parsed).distinctBy { it.id }
            page = result
            cursor = result.text("nextCursor").takeIf(String::isNotBlank)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                runCatching { model.core.invoke("provider_comments_cancel", commentScope(route, requestId)) }
            }
            throw cancelled
        } catch (_: Throwable) {
            error = NativeText(R.string.native_comments_failed)
        } finally {
            if (activeRequest == requestId) {
                loading = false
                loadingMore = false
            }
        }
    }

    // Top-level comments load continuously while scrolling; reply threads stay explicit.
    val nearEnd by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: return@derivedStateOf false
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 3
        }
    }
    LaunchedEffect(nearEnd, cursor, loading, loadingMore, error) {
        if (nearEnd && cursor != null && !loading && !loadingMore && error == null) {
            revision++
        }
    }

    fun reload() {
        rows = emptyList()
        cursor = null
        revision++
    }

    fun toggleLike(comment: CommentUi) {
        actionError = null
        scope.launch {
            try {
                val updated = requestLike(model, route, comment)
                rows = rows.map { if (it.id == updated.id) updated else it }
            } catch (failure: Throwable) {
                actionError = commentFailure(failure, R.string.native_comments_like_failed)
            }
        }
    }

    fun submit() {
        val content = draft.trim()
        if (content.isEmpty() || sending) return
        sending = true
        composerError = null
        scope.launch {
            try {
                val request = JSONObject().put("songId", route.id).put("content", content)
                    .put("replyToCommentId", replyTarget?.id ?: JSONObject.NULL)
                model.core.objectResult("provider_create_comment", commentScope(route).put("request", request))
                draft = ""
                replyTarget = null
                repliesRevision++
                reload()
            } catch (failure: Throwable) {
                composerError = commentFailure(failure, R.string.native_comments_send_failed)
            } finally {
                sending = false
            }
        }
    }

    val writesSupported = page?.optBoolean("writesSupported") == true
    val repliesSupported = page?.optBoolean("repliesSupported") == true
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f).testTag("comments-list"), state = listState,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
            item {
                NativeSectionTitle(route.query)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val sorts = listOf("hot" to R.string.native_comments_hot, "new" to R.string.native_comments_new).filter { (id, _) ->
                        val supported = page?.optJSONArray("supportedSorts")
                        supported == null || (0 until supported.length()).any { supported.optString(it) == id }
                    }.map { (id, label) -> id to stringResource(label) }
                    if (sorts.isNotEmpty()) ButtonGroup(overflowIndicator = { ButtonGroupDefaults.OverflowIndicator(it) }) {
                        sorts.forEach { (id, label) ->
                            toggleableItem(checked = sort == id, label = label, onCheckedChange = { sort = id }, enabled = !loading)
                        }
                    }
                    page?.optLong("total")?.takeIf { it > 0 }?.let { total ->
                        Text(stringResource(R.string.native_comments_total, total), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            items(rows, key = { it.id }) { comment ->
                val id = comment.id
                CommentCard(
                    comment = comment,
                    writesSupported = writesSupported,
                    topLevel = true,
                    repliesSupported = repliesSupported,
                    expanded = id in expandedIds,
                    onToggleReplies = {
                        expandedIds = if (id in expandedIds) expandedIds - id else expandedIds + id
                    },
                    onLike = { toggleLike(comment) },
                    onReply = { replyTarget = comment },
                    replies = {
                        CommentReplies(model, route, comment.id, writesSupported, repliesRevision,
                            onReply = { replyTarget = it }, onError = { actionError = it })
                    },
                )
            }
            if (loading || loadingMore) item { LinearWavyProgressIndicator(Modifier.fillMaxWidth()) }
            error?.let { item {
                Text(it.resolve(), color = MaterialTheme.colorScheme.error)
                NativeTextButton(onClick = { revision++ }) { Text(stringResource(R.string.native_retry)) }
            } }
            actionError?.let { item {
                Text(it.resolve(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
            } }
            if (!loading && error == null && rows.isEmpty()) item { Text(stringResource(R.string.native_comments_empty)) }
        }
        if (writesSupported) {
            Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    replyTarget?.let { target ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.native_comments_reply_to, target.author),
                                style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            NativeTextButton(onClick = { replyTarget = null }) { Text(stringResource(R.string.native_comments_cancel_reply)) }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(draft, { draft = it.take(4000) }, Modifier.weight(1f), enabled = !sending,
                            placeholder = { Text(stringResource(R.string.native_comments_placeholder)) }, maxLines = 4,
                            shape = MaterialTheme.shapes.extraLarge)
                        NativeFilledIconButton(onClick = { submit() }, enabled = draft.isNotBlank() && !sending,
                            modifier = Modifier.testTag("comment-send")) {
                            if (sending) CircularWavyProgressIndicator(Modifier.size(18.dp),
                                stroke = with(LocalDensity.current) { androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx()) })
                            else Icon(NativeIcons.Send, stringResource(R.string.native_comments_send))
                        }
                    }
                    composerError?.let { Text(it.resolve(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium) }
                }
            }
        }
    }
}

@Composable
private fun CommentAvatar(url: String, author: String, modifier: Modifier = Modifier) {
    Box(modifier.clip(MaterialShapes.Circle.toShape()).background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center) {
        Text(author.trim().take(1).ifBlank { "♪" }, style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer)
        if (url.startsWith("https://")) AsyncImage(model = url, contentDescription = null,
            modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
private fun CommentRow(
    comment: CommentUi,
    writesSupported: Boolean,
    avatarSize: Dp,
    onLike: () -> Unit,
    onReply: () -> Unit,
) {
    val author = comment.author.ifBlank { stringResource(R.string.native_comments_anonymous) }
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CommentAvatar(comment.avatarUrl, author, Modifier.size(avatarSize))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(author, style = MaterialTheme.typography.titleSmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (comment.timeMs != null) Text(DateUtils.getRelativeTimeSpanString(comment.timeMs).toString(),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(comment.content, style = MaterialTheme.typography.bodyMedium)
            if (comment.replyToAuthor != null && comment.replyToContent != null) {
                Text("${comment.replyToAuthor}：${comment.replyToContent}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (comment.location != null) Text(stringResource(R.string.native_comments_ip, comment.location),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                else Spacer(Modifier.weight(1f))
                if (writesSupported) {
                    NativeTextButton(onClick = onReply, size = NativeButtonSize.ExtraSmall) {
                        Text(stringResource(R.string.native_comments_reply))
                    }
                    NativeTextButton(onClick = onLike, size = NativeButtonSize.ExtraSmall) {
                        Icon(if (comment.liked) NativeIcons.HeartFilled else NativeIcons.Heart, null, Modifier.size(15.dp),
                            tint = if (comment.liked) MaterialTheme.colorScheme.error else LocalContentColor.current)
                        Spacer(Modifier.width(3.dp))
                        Text(comment.likedCount.toString())
                    }
                } else Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    Icon(NativeIcons.Heart, null, Modifier.size(14.dp))
                    Text(comment.likedCount.toString(), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun CommentCard(
    comment: CommentUi,
    writesSupported: Boolean,
    topLevel: Boolean,
    repliesSupported: Boolean,
    expanded: Boolean,
    onToggleReplies: () -> Unit,
    onLike: () -> Unit,
    onReply: () -> Unit,
    replies: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        CommentRow(comment, writesSupported, if (topLevel) 40.dp else 32.dp, onLike, onReply)
        if (topLevel && repliesSupported && comment.replyCount > 0) {
            Row(Modifier.padding(start = 52.dp)) {
                NativeTextButton(onClick = onToggleReplies, size = NativeButtonSize.ExtraSmall) {
                    Text(stringResource(if (expanded) R.string.native_comments_hide_replies else R.string.native_comments_replies,
                        comment.replyCount))
                    Spacer(Modifier.width(2.dp))
                    Icon(if (expanded) NativeIcons.ChevronUp else NativeIcons.ChevronDown, null, Modifier.size(16.dp))
                }
            }
        }
        if (expanded) replies()
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
    }
}

/** Inline reply thread: first page loads immediately, later pages stay manual. */
@Composable
private fun CommentReplies(
    model: NativeViewModel,
    route: NativeRoute,
    parentId: String,
    writesSupported: Boolean,
    refreshKey: Int,
    onReply: (CommentUi) -> Unit,
    onError: (NativeText) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var items by remember(parentId, refreshKey) { mutableStateOf(emptyList<CommentUi>()) }
    var cursor by remember(parentId, refreshKey) { mutableStateOf<String?>(null) }
    var revision by remember(parentId, refreshKey) { mutableIntStateOf(0) }
    var loading by remember(parentId, refreshKey) { mutableStateOf(false) }
    var error by remember(parentId, refreshKey) { mutableStateOf<NativeText?>(null) }
    var activeRequest by remember { mutableStateOf("") }

    LaunchedEffect(parentId, refreshKey, revision) {
        val requestId = UUID.randomUUID().toString()
        activeRequest = requestId
        val appending = cursor != null
        loading = true
        error = null
        try {
            val result = requestComments(model, route, sort = "hot", cursor = cursor, parentId = parentId, requestId = requestId)
            val parsed = result.optJSONArray("items").objects().map(CommentUi::parse)
            items = (if (appending) items else emptyList()).plus(parsed).distinctBy { it.id }
            cursor = result.text("nextCursor").takeIf(String::isNotBlank)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                runCatching { model.core.invoke("provider_comments_cancel", commentScope(route, requestId)) }
            }
            throw cancelled
        } catch (_: Throwable) {
            error = NativeText(R.string.native_comments_failed)
        } finally {
            if (activeRequest == requestId) loading = false
        }
    }

    Column(Modifier.padding(start = 16.dp)) {
        items.forEach { reply ->
            val replyId = reply.id
            CommentRow(reply, writesSupported, 32.dp,
                onLike = {
                    scope.launch {
                        try {
                            val updated = requestLike(model, route, reply)
                            items = items.map { if (it.id == replyId) updated else it }
                        } catch (failure: Throwable) {
                            onError(commentFailure(failure, R.string.native_comments_like_failed))
                        }
                    }
                },
                onReply = { onReply(reply) })
        }
        if (loading) LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
        error?.let {
            Text(it.resolve(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
            NativeTextButton(onClick = { revision++ }, size = NativeButtonSize.ExtraSmall) {
                Text(stringResource(R.string.native_retry))
            }
        }
        cursor?.let { next ->
            NativeTextButton(enabled = !loading, size = NativeButtonSize.ExtraSmall,
                onClick = { cursor = next; revision++ }, modifier = Modifier.padding(start = 44.dp)) {
                Text(stringResource(R.string.native_comments_more_replies))
            }
        }
    }
}
