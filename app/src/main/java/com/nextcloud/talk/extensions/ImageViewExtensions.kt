/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2023 Marcel Hibbe <dev@mhibbe.de>
 * SPDX-FileCopyrightText: 2022 Tim Krüger <t@timkrueger.me>
 * SPDX-FileCopyrightText: 2022 Nextcloud GmbH
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
@file:Suppress("TooManyFunctions")

package com.nextcloud.talk.extensions

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.util.Log
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.core.graphics.drawable.toDrawable
import coil.ImageLoader
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import coil.load
import coil.request.CachePolicy
import coil.request.Disposable
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.result
import coil.transform.CircleCropTransformation
import coil.transform.RoundedCornersTransformation
import com.google.android.flexbox.FlexboxLayout
import com.nextcloud.talk.R
import com.nextcloud.talk.application.NextcloudTalkApplication
import com.nextcloud.talk.chat.data.model.ChatMessage
import com.nextcloud.talk.chat.data.model.ChatMessage.Companion.GIF_URL_MARKER
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.models.domain.ConversationModel
import com.nextcloud.talk.models.json.conversations.Conversation
import com.nextcloud.talk.models.json.conversations.ConversationEnums
import com.nextcloud.talk.ui.theme.ViewThemeUtils
import com.nextcloud.talk.utils.ApiUtils
import com.nextcloud.talk.utils.DisplayUtils
import com.nextcloud.talk.utils.Mimetype
import com.nextcloud.talk.utils.TextDrawable
import io.reactivex.disposables.Disposables
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import pl.droidsonroids.gif.GifDrawable
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.min

private const val ROUNDING_PIXEL = 16f
private const val TAG = "ImageViewExtensions"

@Deprecated("use other constructor that expects com.nextcloud.talk.models.domain.ConversationModel")
fun ImageView.loadConversationAvatar(
    user: User,
    conversation: Conversation,
    ignoreCache: Boolean,
    viewThemeUtils: ViewThemeUtils?
): io.reactivex.disposables.Disposable =
    loadConversationAvatar(
        user,
        ConversationModel.mapToConversationModel(conversation, user),
        ignoreCache,
        viewThemeUtils
    )

@Suppress("ReturnCount")
fun ImageView.loadConversationAvatar(
    user: User,
    conversation: ConversationModel,
    ignoreCache: Boolean,
    viewThemeUtils: ViewThemeUtils?
): io.reactivex.disposables.Disposable {
    val imageRequestUri = ApiUtils.getUrlForConversationAvatarWithVersion(
        1,
        user.baseUrl,
        conversation.token,
        DisplayUtils.isDarkModeOn(this.context),
        conversation.avatarVersion
    )

    if (conversation.avatarVersion.isNullOrEmpty() && viewThemeUtils != null) {
        when (conversation.type) {
            ConversationEnums.ConversationType.ROOM_GROUP_CALL ->
                return loadDefaultGroupCallAvatar(viewThemeUtils)

            ConversationEnums.ConversationType.ROOM_PUBLIC_CALL ->
                return loadDefaultPublicCallAvatar(viewThemeUtils)

            else -> {}
        }
    }

    // these placeholders are only used when the request fails completely. The server also return default avatars
    // when no own images are set. (although these default avatars can not be themed for the android app..)
    val errorPlaceholder =
        when (conversation.type) {
            ConversationEnums.ConversationType.ROOM_GROUP_CALL ->
                ContextCompat.getDrawable(context, R.drawable.ic_circular_group)

            ConversationEnums.ConversationType.ROOM_PUBLIC_CALL ->
                ContextCompat.getDrawable(context, R.drawable.ic_circular_link)

            else -> ContextCompat.getDrawable(context, R.drawable.account_circle_96dp)
        }

    return loadAvatarInternal(user, imageRequestUri, ignoreCache, errorPlaceholder)
}

fun ImageView.loadUserAvatar(
    user: User,
    avatarId: String,
    requestBigSize: Boolean = true,
    ignoreCache: Boolean
): io.reactivex.disposables.Disposable {
    val imageRequestUri = ApiUtils.getUrlForAvatar(
        user.baseUrl!!,
        avatarId,
        requestBigSize
    )

    return loadAvatarInternal(user, imageRequestUri, ignoreCache, null)
}

fun ImageView.loadFederatedUserAvatar(message: ChatMessage): io.reactivex.disposables.Disposable {
    val cloudId = message.actorId!!
    val darkTheme = if (DisplayUtils.isDarkModeOn(context)) 1 else 0
    val ignoreCache = false
    val requestBigSize = true
    return loadFederatedUserAvatar(
        message.activeUser!!,
        message.activeUser!!.baseUrl!!,
        message.token!!,
        cloudId,
        darkTheme,
        requestBigSize,
        ignoreCache
    )
}

@Suppress("LongParameterList")
fun ImageView.loadFederatedUserAvatar(
    user: User,
    baseUrl: String,
    token: String,
    cloudId: String,
    darkTheme: Int,
    requestBigSize: Boolean = true,
    ignoreCache: Boolean
): io.reactivex.disposables.Disposable {
    val imageRequestUri = ApiUtils.getUrlForFederatedAvatar(
        baseUrl,
        token,
        cloudId,
        darkTheme,
        requestBigSize
    )
    Log.d(TAG, "federated avatar URL: $imageRequestUri")

    return loadAvatarInternal(user, imageRequestUri, ignoreCache, null)
}

@OptIn(ExperimentalCoilApi::class)
private fun ImageView.loadAvatarInternal(
    user: User?,
    url: String,
    ignoreCache: Boolean,
    errorPlaceholder: Drawable?
): io.reactivex.disposables.Disposable {
    val cachePolicy = if (ignoreCache) {
        CachePolicy.WRITE_ONLY
    } else {
        CachePolicy.ENABLED
    }

    if (ignoreCache && this.result is SuccessResult) {
        val result = this.result as SuccessResult
        val memoryCacheKey = result.memoryCacheKey
        val memoryCache = context.imageLoader.memoryCache
        memoryCacheKey?.let { memoryCache?.remove(it) }

        val diskCacheKey = result.diskCacheKey
        val diskCache = context.imageLoader.diskCache
        diskCacheKey?.let { diskCache?.remove(it) }
    }

    val urlNew = generateImageUrl(url)

    return DisposableWrapper(
        load(urlNew) {
            user?.let {
                addHeader(
                    "Authorization",
                    ApiUtils.getCredentials(user.username, user.token)!!
                )
            }
            transformations(CircleCropTransformation())
            error(errorPlaceholder ?: ContextCompat.getDrawable(context, R.drawable.account_circle_96dp))
            fallback(errorPlaceholder ?: ContextCompat.getDrawable(context, R.drawable.account_circle_96dp))
            listener(onError = { _, result ->
                Log.w(TAG, "Can't load avatar with URL: $url", result.throwable)
            })
            memoryCachePolicy(cachePolicy)
            diskCachePolicy(cachePolicy)
        }
    )
}

@Deprecated("Use function loadAvatar", level = DeprecationLevel.WARNING)
fun ImageView.loadAvatarWithUrl(user: User? = null, url: String): io.reactivex.disposables.Disposable =
    loadAvatarInternal(user, url, false, null)

fun ImageView.loadPhoneAvatar(viewThemeUtils: ViewThemeUtils): io.reactivex.disposables.Disposable {
    val drawable = viewThemeUtils.talk.themePlaceholderAvatar(this, R.drawable.ic_phone_small)
    return loadUserAvatar(drawable)
}

fun ImageView.loadThumbnail(url: String, user: User): io.reactivex.disposables.Disposable {
    val requestBuilder = ImageRequest.Builder(context)
        .data(url)
        .crossfade(true)
        .target(this)
        .transformations(CircleCropTransformation())

    val layers = arrayOfNulls<Drawable>(2)
    layers[0] = ContextCompat.getDrawable(context, R.drawable.ic_launcher_background)
    layers[1] = ContextCompat.getDrawable(context, R.drawable.ic_launcher_foreground)
    requestBuilder.placeholder(LayerDrawable(layers))

    if (url.startsWith(user.baseUrl!!) &&
        (url.contains("index.php/core/preview") || url.contains("/avatar/"))
    ) {
        requestBuilder.addHeader(
            "Authorization",
            ApiUtils.getCredentials(user.username, user.token)!!
        )
    }

    return DisposableWrapper(context.imageLoader.enqueue(requestBuilder.build()))
}

fun ImageView.loadImage(url: String, user: User, placeholder: Drawable? = null): io.reactivex.disposables.Disposable {
    val isGif = url.contains(GIF_URL_MARKER)

    if (isGif) {
        // 正文大图 GIF：复用引用图/全屏页的 cacheDir/<fileName> 缓存，二次进入本地直出
        val downloadUrl = url.substringBeforeLast('#')
        val fileName = Uri.decode(downloadUrl.substringAfterLast('/'))
        if (fileName.isNotEmpty() &&
            !user.baseUrl.isNullOrEmpty() &&
            !user.userId.isNullOrEmpty() &&
            !user.username.isNullOrEmpty() &&
            !user.token.isNullOrEmpty()
        ) {
            downloadAndShowGif(downloadUrl, fileName, user) {
                // 下载失败回退：Coil 直接加载原始 GIF（不加圆角，保留动画）
                context.imageLoader.enqueue(
                    ImageRequest.Builder(context)
                        .data(downloadUrl)
                        .crossfade(false)
                        .target(this)
                        .apply {
                            ApiUtils.getCredentials(user.username, user.token)?.let { addHeader("Authorization", it) }
                        }
                        .build()
                )
            }
        }
        return Disposables.empty()
    }

    var finalPlaceholder = placeholder
    if (finalPlaceholder == null) {
        finalPlaceholder = ContextCompat.getDrawable(context!!, R.drawable.ic_mimetype_file)
    }

    val requestBuilder = ImageRequest.Builder(context)
        .data(url)
        .crossfade(true)
        .target(this)
        .placeholder(finalPlaceholder)
        .error(finalPlaceholder)
        .transformations(
            RoundedCornersTransformation(ROUNDING_PIXEL, ROUNDING_PIXEL, ROUNDING_PIXEL, ROUNDING_PIXEL)
        )

    if (url.startsWith(user.baseUrl!!) &&
        (url.contains("index.php/core/preview") || url.contains("/avatar/"))
    ) {
        requestBuilder.addHeader("Authorization", ApiUtils.getCredentials(user.username, user.token)!!)
    }

    return DisposableWrapper(context.imageLoader.enqueue(requestBuilder.build()))
}

fun ImageView.loadAvatarOrImagePreview(
    url: String,
    user: User,
    placeholder: Drawable? = null
): io.reactivex.disposables.Disposable =
    if (url.contains("/avatar/")) {
        loadAvatarInternal(user, url, false, null)
    } else {
        loadImage(url, user, placeholder)
    }

fun ImageView.loadUserAvatar(any: Any?): io.reactivex.disposables.Disposable =
    DisposableWrapper(
        load(any) {
            transformations(CircleCropTransformation())
        }
    )

fun ImageView.loadSystemAvatar(): io.reactivex.disposables.Disposable {
    val layers = arrayOfNulls<Drawable>(2)
    layers[0] = ContextCompat.getDrawable(context, R.drawable.ic_launcher_background)
    layers[1] = ContextCompat.getDrawable(context, R.drawable.ic_launcher_foreground)
    val layerDrawable = LayerDrawable(layers)
    val data: Any = layerDrawable

    return DisposableWrapper(
        load(data) {
            transformations(CircleCropTransformation())
        }
    )
}

fun ImageView.loadNoteToSelfAvatar() {
    val layers = arrayOfNulls<Drawable>(2)
    layers[0] = ContextCompat.getDrawable(context, R.drawable.ic_launcher_background)
    layers[1] = ContextCompat.getDrawable(context, R.drawable.ic_note_to_self)
    val layerDrawable = LayerDrawable(layers)
    setImageDrawable(CircularDrawable(layerDrawable))
}

fun ImageView.loadFirstLetterAvatar(name: String): io.reactivex.disposables.Disposable {
    val layers = arrayOfNulls<Drawable>(2)
    layers[0] = ContextCompat.getDrawable(context, R.drawable.ic_launcher_background)
    layers[1] = createTextDrawable(context, name.trimStart().uppercase(Locale.ROOT))

    val layerDrawable = LayerDrawable(layers)
    val data: Any = layerDrawable

    return DisposableWrapper(
        load(data) {
            transformations(CircleCropTransformation())
        }
    )
}

fun ImageView.loadChangelogBotAvatar(): io.reactivex.disposables.Disposable = loadSystemAvatar()

fun ImageView.loadBotsAvatar(): io.reactivex.disposables.Disposable {
    val layers = arrayOfNulls<Drawable>(2)
    layers[0] = context.getColor(R.color.black).toDrawable()
    layers[1] = TextDrawable(context, ">")
    val layerDrawable = LayerDrawable(layers)
    val data: Any = layerDrawable

    return DisposableWrapper(
        load(data) {
            transformations(CircleCropTransformation())
        }
    )
}

fun ImageView.loadDefaultGroupCallAvatar(viewThemeUtils: ViewThemeUtils): io.reactivex.disposables.Disposable {
    val data: Any = viewThemeUtils.talk.themePlaceholderAvatar(this, R.drawable.ic_avatar_group_small) as Any
    return loadUserAvatar(data)
}

fun ImageView.loadTeamAvatar(viewThemeUtils: ViewThemeUtils): io.reactivex.disposables.Disposable {
    val data: Any = viewThemeUtils.talk.themePlaceholderAvatar(this, R.drawable.ic_avatar_team_small) as Any
    return loadUserAvatar(data)
}

fun ImageView.loadDefaultAvatar(viewThemeUtils: ViewThemeUtils): io.reactivex.disposables.Disposable {
    val data: Any = viewThemeUtils.talk.themePlaceholderAvatar(this, R.drawable.account_circle_96dp) as Any
    return loadUserAvatar(data)
}

fun ImageView.loadDefaultPublicCallAvatar(viewThemeUtils: ViewThemeUtils): io.reactivex.disposables.Disposable {
    val data: Any = viewThemeUtils.talk.themePlaceholderAvatar(this, R.drawable.ic_avatar_link) as Any
    return loadUserAvatar(data)
}

fun ImageView.loadMailAvatar(viewThemeUtils: ViewThemeUtils): io.reactivex.disposables.Disposable {
    val data: Any = viewThemeUtils.talk.themePlaceholderAvatar(this, R.drawable.ic_avatar_mail) as Any
    return loadUserAvatar(data)
}

fun ImageView.loadGuestAvatar(user: User, name: String, big: Boolean): io.reactivex.disposables.Disposable =
    loadGuestAvatar(user.baseUrl!!, name, big)

fun ImageView.loadGuestAvatar(baseUrl: String, name: String, big: Boolean): io.reactivex.disposables.Disposable {
    val imageRequestUri = ApiUtils.getUrlForGuestAvatar(
        baseUrl,
        name,
        big
    )
    return DisposableWrapper(
        load(imageRequestUri) {
            transformations(CircleCropTransformation())
            listener(onError = { _, result ->
                Log.w(TAG, "Can't load guest avatar with URL: $imageRequestUri", result.throwable)
            })
        }
    )
}

fun generateImageUrl(url: String): String {
    val path = url.substringBefore('?').substringBefore('#')
    if (path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg")) {
        return url
    }
    return "${url}.png"
}

@Suppress("MagicNumber")
private fun createTextDrawable(context: Context, letter: String): Drawable {
    val size = 100
    val bitmap = createBitmap(size, size)
    val canvas = Canvas(bitmap)

    val paint = Paint().apply {
        color = ResourcesCompat.getColor(context.resources, R.color.grey_600, null)
        style = Paint.Style.FILL
    }
    canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)

    val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = size / 2f
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }

    val xPos = size / 2f
    val yPos = (canvas.height / 2 - (textPaint.descent() + textPaint.ascent()) / 2)
    canvas.drawText(letter.take(1), xPos, yPos, textPaint)

    return bitmap.toDrawable(context.resources)
}

private class DisposableWrapper(private val disposable: coil.request.Disposable) :
    io.reactivex.disposables
        .Disposable {

    override fun dispose() {
        disposable.dispose()
    }

    override fun isDisposed(): Boolean = disposable.isDisposed
}

private class CircularDrawable(private val sourceDrawable: Drawable) : Drawable() {

    private val bitmap: Bitmap = drawableToBitmap(sourceDrawable)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    }

    private val rect = RectF()
    private var radius = 0f

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rect.set(bounds)

        radius = min(rect.width() / 2.0f, rect.height() / 2.0f)

        val matrix = Matrix()
        val scale: Float
        var dx = 0f
        var dy = 0f

        if (bitmap.width * rect.height() > rect.width() * bitmap.height) {
            // Taller than wide, scale to height and center horizontally
            scale = rect.height() / bitmap.height.toFloat()
            dx = (rect.width() - bitmap.width * scale) / 2.0f
        } else {
            // Wider than tall, scale to width and center vertically
            scale = rect.width() / bitmap.width.toFloat()
            dy = (rect.height() - bitmap.height * scale) / 2.0f
        }

        matrix.setScale(scale, scale)
        matrix.postTranslate(dx.toInt().toFloat() + rect.left, dy.toInt().toFloat() + rect.top)
        paint.shader.setLocalMatrix(matrix)
    }

    override fun draw(canvas: Canvas) {
        canvas.drawCircle(rect.centerX(), rect.centerY(), radius, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated(
        "This method is no longer used in graphics optimizations",
        ReplaceWith("PixelFormat.TRANSLUCENT", "android.graphics.PixelFormat")
    )
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getIntrinsicWidth(): Int = sourceDrawable.intrinsicWidth

    override fun getIntrinsicHeight(): Int = sourceDrawable.intrinsicHeight

    companion object {

        private fun drawableToBitmap(drawable: Drawable): Bitmap {
            if (drawable is BitmapDrawable) {
                if (drawable.bitmap != null) {
                    return drawable.bitmap
                }
            }

            val width = if (drawable.intrinsicWidth > 0) drawable.intrinsicWidth else 1
            val height = if (drawable.intrinsicHeight > 0) drawable.intrinsicHeight else 1
            return drawable.toBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
    }
}

private const val MIN_IMAGE_HEIGHT = 100F
private const val MAX_IMAGE_WIDTH_RATIO = 0.5f
private const val MAX_IMAGE_HEIGHT_RATIO = 0.26f
private const val ROUNDING_minWidth = 72F
private const val ROUNDING_minHeight = 72F
fun ImageView.configureQuotedMessageImageSize(context: Context) {
    val maxImageWidth = (DisplayUtils.getScreenWidth(context) * MAX_IMAGE_WIDTH_RATIO).toInt()
    val screenHeight = DisplayUtils.getScreenHeight(context)
    val maxImageHeight = (screenHeight * MAX_IMAGE_HEIGHT_RATIO).toInt()
    this.maxWidth = maxImageWidth
    this.maxHeight = maxImageHeight
    this.minimumHeight = DisplayUtils.convertDpToPixel(MIN_IMAGE_HEIGHT, context).toInt()
    this.minimumWidth = DisplayUtils.convertDpToPixel(ROUNDING_minWidth, context).toInt()
    this.minimumHeight = DisplayUtils.convertDpToPixel(ROUNDING_minHeight, context).toInt()
    val layoutParams = this.layoutParams as? FlexboxLayout.LayoutParams
    layoutParams?.flexGrow = 0f
    this.layoutParams = layoutParams
}

private const val ROUNDING_PIXEL_8 = 8f
fun ImageView.loadRoundedImageFor8px(
    data: Any?,
    imageLoader: ImageLoader = context.imageLoader,
    builder: ImageRequest.Builder.() -> Unit = {}
): Disposable {
    val request = ImageRequest.Builder(context)
        .data(data)
        .target(this)
        .apply(builder).transformations(RoundedCornersTransformation(ROUNDING_PIXEL_8))
        .build()
    return imageLoader.enqueue(request)
}

/**
 * 加载消息中的图片（含引用消息缩略图）：
 * - 普通图片：沿用 Coil + 圆角变换，加载服务端 preview 缩略图；
 * - GIF 图片：下载原始 GIF 到 cacheDir，使用 GifDrawable 播放动画。
 *   这样与全屏预览页（FullScreenImageActivity）使用同一份原始文件和同一个播放引擎，
 *   避免 Coil 的 RoundedCornersTransformation 把 GIF 强制解码成静态首帧。
 *
 * @param message 图片所属的 ChatMessage（从其 selectedIndividualHashMap 读取真实文件信息）
 * @param previewUrl 服务端 preview URL（非 GIF 时使用）
 * @param activeUser 用于下载原始文件时进行鉴权
 */
fun ImageView.loadMessageImage(
    message: ChatMessage,
    previewUrl: String,
    activeUser: User?,
    imageLoader: ImageLoader = context.imageLoader,
    builder: ImageRequest.Builder.() -> Unit = {}
): Disposable? {
    val originalFileName = message.selectedIndividualHashMap?.get(KEY_NAME)
    val originalFilePath = message.selectedIndividualHashMap?.get(KEY_PATH)
    val mimetype = message.selectedIndividualHashMap?.get(KEY_MIMETYPE)

    if (
        mimetype == Mimetype.IMAGE_GIF &&
        !originalFileName.isNullOrEmpty() &&
        !originalFilePath.isNullOrEmpty() &&
        !activeUser?.baseUrl.isNullOrEmpty() &&
        !activeUser?.userId.isNullOrEmpty() &&
        !activeUser?.username.isNullOrEmpty() &&
        !activeUser?.token.isNullOrEmpty()
    ) {
        loadGifIntoImageView(originalFileName, originalFilePath, activeUser, previewUrl, imageLoader, builder)
        return null
    }

    return loadRoundedImageFor8px(previewUrl, imageLoader, builder)
}

/**
 * 下载原始 GIF 到 cacheDir（复用全屏预览页的文件名约定）并用 GifDrawable 播放。
 * 若本地缓存已存在则直接显示，避免重复下载。下载失败时回退到 Coil 缩略图。
 */
private fun ImageView.loadGifIntoImageView(
    fileName: String,
    remotePath: String,
    user: User,
    previewUrl: String,
    imageLoader: ImageLoader,
    builder: ImageRequest.Builder.() -> Unit
) {
    val downloadUrl = ApiUtils.getUrlForFileDownload(user.baseUrl!!, user.userId!!, remotePath.trimStart('/'))
    downloadAndShowGif(downloadUrl, fileName, user) {
        loadRoundedImageFor8px(previewUrl, imageLoader, builder)
    }
}

/**
 * 下载原始 GIF 到 cacheDir（与全屏预览页共用文件名约定）并用 GifDrawable 播放。
 * 缓存命中时直接显示；失败时回调 onFailure 由调用方决定回退方式。
 */
private fun ImageView.downloadAndShowGif(
    downloadUrl: String,
    fileName: String,
    user: User,
    onFailure: () -> Unit
) {
    val cachedFile = File(context.cacheDir, fileName)
    if (cachedFile.exists()) {
        showGifDrawable(cachedFile)
        return
    }

    CoroutineScope(Dispatchers.IO).launch {
        try {
            val requestBuilder = Request.Builder().url(downloadUrl)
            ApiUtils.getCredentials(user.username, user.token)?.let {
                requestBuilder.header("Authorization", it)
            }
            val okHttpClient = NextcloudTalkApplication.sharedApplication?.okHttpClient ?: return@launch
            okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body ?: return@use
                    val tmpFile = File(context.cacheDir, fileName + "_")
                    FileOutputStream(tmpFile).use { output ->
                        body.byteStream().use { input -> input.copyTo(output) }
                    }
                    tmpFile.renameTo(cachedFile)
                }
            }
            withContext(Dispatchers.Main) {
                if (cachedFile.exists()) showGifDrawable(cachedFile) else onFailure()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to download GIF $fileName, fallback", e)
            withContext(Dispatchers.Main) { onFailure() }
        }
    }
}

private fun ImageView.showGifDrawable(file: File) {
    try {
        // 复用 ViewHolder 时先释放旧的 GifDrawable，避免动画继续占用资源
        (drawable as? GifDrawable)?.let {
            if (!it.isRecycled) {
                it.stop()
                it.recycle()
            }
        }
        setImageDrawable(GifDrawable(file.absolutePath))
    } catch (e: Exception) {
        Log.w(TAG, "Failed to create GifDrawable from ${file.absolutePath}", e)
    }
}

private const val KEY_NAME = "name"
private const val KEY_PATH = "path"
private const val KEY_MIMETYPE = "mimetype"
