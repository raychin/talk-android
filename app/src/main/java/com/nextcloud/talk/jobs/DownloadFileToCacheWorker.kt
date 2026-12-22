/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2022 Andy Scherzinger <info@andy-scherzinger.de>
 * SPDX-FileCopyrightText: 2021 Marcel Hibbe <dev@mhibbe.de>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.jobs

import android.content.Context
import android.net.Uri
import android.util.Log
import android.util.Xml
import androidx.work.Data
import androidx.work.Worker
import androidx.work.WorkerParameters
import autodagger.AutoInjector
import com.nextcloud.talk.api.NcApi
import com.nextcloud.talk.application.NextcloudTalkApplication
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.users.UserManager
import com.nextcloud.talk.utils.ApiUtils
import com.nextcloud.talk.utils.database.user.CurrentUserProviderOld
import com.nextcloud.talk.utils.preferences.AppPreferences
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import javax.inject.Inject

@AutoInjector(NextcloudTalkApplication::class)
class DownloadFileToCacheWorker(val context: Context, workerParameters: WorkerParameters) :
    Worker(context, workerParameters) {

    private var totalFileSize: Long = -1

    @Inject
    lateinit var ncApi: NcApi

    @Inject
    lateinit var userManager: UserManager

    @Inject
    lateinit var currentUserProvider: CurrentUserProviderOld

    @Inject
    lateinit var appPreferences: AppPreferences

    override fun doWork(): Result {
        NextcloudTalkApplication.sharedApplication!!.componentApplication.inject(this)

        if (totalFileSize > -1) {
            setProgressAsync(Data.Builder().putInt(PROGRESS, 0).build())
        }

        try {
            // checkNotNull 直接返回非空值，显式声明类型，不依赖智能转换
            val currentUser: User = checkNotNull(currentUserProvider.currentUser.blockingGet())
            val baseUrl: String = checkNotNull(inputData.getString(KEY_BASE_URL))
            val userId: String = checkNotNull(inputData.getString(KEY_USER_ID))
            val attachmentFolder: String = checkNotNull(inputData.getString(KEY_ATTACHMENT_FOLDER))
            val fileName: String = checkNotNull(inputData.getString(KEY_FILE_NAME))
            val remotePath: String = checkNotNull(inputData.getString(KEY_FILE_PATH))
            totalFileSize = (inputData.getLong(KEY_FILE_SIZE, -1))

            // 合并转发快照的路径属于转发者/原发送者，跨用户 DAV 会被服务端拒绝；
            // 先按 fileId 在接收者自己的命名空间做 DAV SEARCH 解析（对齐 iOS getFileById），
            // 解析成功则用接收者自己的路径下载；失败再回退快照路径。
            val downloadUserId = inputData.getString(KEY_DOWNLOAD_USER_ID)?.takeIf { it.isNotEmpty() }
            val fileId = inputData.getString(KEY_FILE_ID)?.takeIf { it.isNotEmpty() }
            // getCredentials 可返回 null（账号信息缺失），此时无法鉴权，直接失败
            val credentials: String = ApiUtils.getCredentials(currentUser.username, currentUser.token)
                ?: run {
                    Log.e(TAG, "Credentials are null, cannot download file $fileName")
                    return Result.failure()
                }

            var davUserId: String = userId
            var davRemotePath: String = remotePath

            if (downloadUserId != null && fileId != null) {
                // 第一层：DAV SEARCH 按 fileId 在接收者命名空间解析
                var resolvedPath: String? = resolveRemotePathById(baseUrl, credentials, userId, fileId)
                if (resolvedPath == null) {
                    // 第二层：共享挂载的 fileId 可能与原始 fileId 不同，
                    // PROPFIND 接收者对应目录（Depth 1），按文件名匹配
                    resolvedPath = resolvePathByName(baseUrl, credentials, userId, remotePath, attachmentFolder, fileName)
                }
                if (resolvedPath != null) {
                    davUserId = userId
                    davRemotePath = resolvedPath
                    Log.d(TAG, "Resolved file in current user namespace: $resolvedPath")
                } else {
                    Log.w(TAG, "File not visible to current user, fallback to snapshot path")
                    davUserId = downloadUserId
                }
            }

            val url = ApiUtils.getUrlForFileDownload(baseUrl, davUserId, davRemotePath)

            return downloadFile(currentUser, credentials, url, fileName)
        } catch (e: IllegalStateException) {
            Log.e(javaClass.simpleName, "Something went wrong when trying to download file", e)
            return Result.failure()
        }
    }

    /**
     * DAV SEARCH：在接收者命名空间内按 fileId 解析真实挂载路径（对齐 iOS NCAPIController.getFileById）。
     * @return 接收者命名空间内的相对路径（如 "Talk/IMG.jpg"）；不可见或失败返回 null
     */
    private fun resolveRemotePathById(
        baseUrl: String,
        credentials: String,
        userId: String,
        fileId: String
    ): String? {
        return try {
            val searchUrl = baseUrl.trimEnd('/') + "/remote.php/dav/"
            val requestBody: RequestBody =
                buildDavSearchBody(userId, fileId).toRequestBody("text/xml; charset=utf-8".toMediaType())
            val response = ncApi.searchFileById(credentials, searchUrl, requestBody).execute()
            Log.d(TAG, "DAV SEARCH code=${response.code()}")
            if (!response.isSuccessful) {
                return null
            }
            val xml = response.body()?.string() ?: return null
            parseHrefFromMultistatus(xml, userId)
        } catch (e: Exception) {
            Log.e(TAG, "DAV SEARCH by fileId failed", e)
            null
        }
    }

    private fun buildDavSearchBody(userId: String, fileId: String): String =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <d:searchrequest xmlns:d="DAV:">
          <d:basicsearch>
            <d:select>
              <d:prop>
                <d:displayname/>
                <d:getcontenttype/>
                <d:getcontentlength/>
                <d:getetag/>
                <oc:fileid xmlns:oc="http://owncloud.org/ns"/>
                <oc:permissions xmlns:oc="http://owncloud.org/ns"/>
                <oc:id xmlns:oc="http://owncloud.org/ns"/>
              </d:prop>
            </d:select>
            <d:from>
              <d:scope>
                <d:href>/files/$userId</d:href>
                <d:depth>infinity</d:depth>
              </d:scope>
            </d:from>
            <d:where>
              <d:eq>
                <d:prop>
                  <oc:fileid xmlns:oc="http://owncloud.org/ns"/>
                </d:prop>
                <d:literal>$fileId</d:literal>
              </d:eq>
            </d:where>
            <d:orderby/>
          </d:basicsearch>
        </d:searchrequest>
        """.trimIndent()

    /**
     * 从 207 Multi-Status 响应中取第一个 href，去掉 "/remote.php/dav/files/<userId>/" 前缀。
     */
    private fun parseHrefFromMultistatus(xml: String, userId: String): String? {
        return try {
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(xml))
            var href: String? = null
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT && href == null) {
                if (eventType == XmlPullParser.START_TAG && parser.name.equals("href", ignoreCase = true)) {
                    href = parser.nextText()
                } else {
                    eventType = parser.next()
                }
            }
            val decoded = href?.let { Uri.decode(it) } ?: run {
                Log.d(TAG, "DAV SEARCH returned no href (file not visible to current user)")
                return null
            }
            Log.d(TAG, "DAV SEARCH href=$decoded")
            // href 可能是绝对路径（/remote.php/dav/files/<uid>/...）或完整 URL，统一截取 files/<uid>/ 之后的部分
            val marker = "/remote.php/dav/files/$userId/"
            val index = decoded.indexOf(marker)
            if (index >= 0) decoded.substring(index + marker.length) else null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse multistatus response", e)
            null
        }
    }

    /**
     * PROPFIND 接收者命名空间内快照路径所在目录（Depth 1），按文件名匹配共享挂载。
     * @return 接收者命名空间内的相对路径；不可见或失败返回 null
     */
    private fun resolvePathByName(
        baseUrl: String,
        credentials: String,
        userId: String,
        snapshotPath: String,
        attachmentFolder: String,
        fileName: String
    ): String? {
        return try {
            // 快照路径的目录（如 "Talk"），无目录时用附件目录兜底
            val dir = snapshotPath.substringBeforeLast('/', "").ifEmpty { attachmentFolder.trim('/') }
            val propfindUrl = baseUrl.trimEnd('/') + "/remote.php/dav/files/" + userId + "/" + Uri.encode(dir, "/")
            val body = """
                <?xml version="1.0" encoding="UTF-8"?>
                <d:propfind xmlns:d="DAV:">
                  <d:prop>
                    <d:displayname/>
                    <d:getcontenttype/>
                    <d:resourcetype/>
                  </d:prop>
                </d:propfind>
            """.trimIndent().toRequestBody("text/xml; charset=utf-8".toMediaType())
            val response = ncApi.propfindFolder(credentials, propfindUrl, "1", body).execute()
            Log.d(TAG, "PROPFIND code=${response.code()} dir=$dir")
            if (!response.isSuccessful) {
                return null
            }
            val xml = response.body()?.string() ?: return null
            val target = "/" + fileName
            for (raw in parseAllHrefs(xml)) {
                val decoded = Uri.decode(raw)
                if (decoded.endsWith(target)) {
                    val marker = "/remote.php/dav/files/$userId/"
                    val index = decoded.indexOf(marker)
                    if (index >= 0) {
                        return decoded.substring(index + marker.length)
                    }
                }
            }
            Log.d(TAG, "PROPFIND: no entry matches $fileName in $dir")
            null
        } catch (e: Exception) {
            Log.e(TAG, "PROPFIND by name failed", e)
            null
        }
    }

    private fun parseAllHrefs(xml: String): List<String> {
        val hrefs = mutableListOf<String>()
        return try {
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(xml))
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG && parser.name.equals("href", ignoreCase = true)) {
                    hrefs.add(parser.nextText())
                }
                eventType = parser.next()
            }
            hrefs
        } catch (e: Exception) {
            hrefs
        }
    }

    private fun downloadFile(currentUser: User, credentials: String, url: String, fileName: String): Result {
        val downloadCall = ncApi.downloadFile(credentials, url)

        return executeDownload(downloadCall.execute().body(), fileName)
    }

    private fun executeDownload(body: ResponseBody?, fileName: String): Result {
        if (body == null) {
            Log.e(TAG, "Response body when downloading $fileName is null!")
            return Result.failure()
        }

        var count: Int
        val data = ByteArray(BYTE_UNIT_DIVIDER * DATA_BYTES)
        val bis: InputStream = BufferedInputStream(body.byteStream(), BYTE_UNIT_DIVIDER * DOWNLOAD_STREAM_SIZE)
        val outputFile = File(context.cacheDir, fileName + "_")
        val output: OutputStream = FileOutputStream(outputFile)
        var total: Long = 0
        val startTime = System.currentTimeMillis()
        var timeCount = 1

        count = bis.read(data)

        while (count != -1) {
            if (totalFileSize > -1) {
                total += count.toLong()
                val progress = (total * COMPLETE_PERCENTAGE / totalFileSize).toInt()
                val currentTime = System.currentTimeMillis() - startTime
                if (currentTime > PROGRESS_THRESHOLD * timeCount) {
                    setProgressAsync(Data.Builder().putInt(PROGRESS, progress).build())
                    timeCount++
                }
            }
            output.write(data, 0, count)
            count = bis.read(data)
        }

        output.flush()
        output.close()
        bis.close()

        return onDownloadComplete(fileName)
    }

    private fun onDownloadComplete(fileName: String): Result {
        val tempFile = File(context.cacheDir, fileName + "_")
        val targetFile = File(context.cacheDir, fileName)

        return if (tempFile.renameTo(targetFile)) {
            setProgressAsync(Data.Builder().putBoolean(SUCCESS, true).build())
            Result.success()
        } else {
            Result.failure()
        }
    }

    companion object {
        const val TAG = "DownloadFileToCache"
        const val KEY_BASE_URL = "KEY_BASE_URL"
        const val KEY_USER_ID = "KEY_USER_ID"
        const val KEY_ATTACHMENT_FOLDER = "KEY_ATTACHMENT_FOLDER"
        const val KEY_FILE_NAME = "KEY_FILE_NAME"
        const val KEY_FILE_PATH = "KEY_FILE_PATH"
        const val KEY_FILE_SIZE = "KEY_FILE_SIZE"
        const val KEY_DOWNLOAD_USER_ID = "KEY_DOWNLOAD_USER_ID"
        const val KEY_FILE_ID = "KEY_FILE_ID"
        const val PROGRESS = "PROGRESS"
        const val SUCCESS = "SUCCESS"
        const val BYTE_UNIT_DIVIDER = 1024
        const val DATA_BYTES = 4
        const val DOWNLOAD_STREAM_SIZE = 8
        const val COMPLETE_PERCENTAGE = 100
        const val PROGRESS_THRESHOLD = 50
    }
}
