package io.github.zyang2688.tailsend

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 球菜单“拍照发送…”：打开系统相机，拍好在相机里点确认就直接发给这台设备；取消就什么都不发。
 * 自己什么都不显示。拍照由系统相机做，TailSend 不用（也不要在清单里声明）相机权限——声明了反而必须先授权才能调系统相机。
 * 照片只写进缓存目录，不进相册。
 */
class PhotoActivity : Activity() {
    private var file: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 相机开着时系统可能把这页回收：回来重建后接着等结果
        savedInstanceState?.getString("file")?.let { file = File(it); return }
        val dir = photoDir(this).apply { mkdirs() }
        dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 3600_000L }?.forEach { it.delete() }
        val f = File(dir, "照片 " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.ROOT).format(Date()) + ".jpg")
        file = f
        val out = Uri.Builder().scheme("content").authority("$packageName.photo").appendPath(f.name).build()
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                .putExtra(MediaStore.EXTRA_OUTPUT, out)
                .apply { clipData = ClipData.newRawUri("", out) }
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION), 1)
        } catch (e: Exception) {
            android.util.Log.w(TailApp.TAG, "photo", e)
            TailApp.of(this).toast(if (e is ActivityNotFoundException) "没有相机" else "打不开相机")
            finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("file", file?.path)
    }

    @Deprecated("Activity 自带的就够用")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val f = file
        val ball = intent.getStringExtra("ball")
        if (f != null && ball != null && resultCode == RESULT_OK && f.length() > 0) TailService.photoTaken(this, ball, f)
        else {
            f?.delete()
            if (resultCode == RESULT_OK) TailApp.of(this).toast("拍照失败")
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        fun photoDir(c: Context) = File(c.cacheDir, "photos")

        /** 从悬浮球打开。CLEAR_TASK：上次拍到一半切走了，这次重新开，不接着上次那台设备的。 */
        fun open(c: Context, ballId: String) {
            try {
                c.startActivity(Intent(c, PhotoActivity::class.java).putExtra("ball", ballId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
            } catch (e: Exception) { android.util.Log.w(TailApp.TAG, "photo", e) }
        }
    }
}

/** 给系统相机一个能写照片的地址。不对外开放，只有 PhotoActivity 临时授权的那一个文件能读写。 */
class PhotoProvider : ContentProvider() {
    override fun onCreate() = true

    private fun fileOf(uri: Uri): File {
        val name = uri.pathSegments.singleOrNull()
        if (name.isNullOrEmpty() || name.contains('/') || name == "." || name == "..") throw FileNotFoundException(uri.toString())
        return File(PhotoActivity.photoDir(context!!), name)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(fileOf(uri), ParcelFileDescriptor.parseMode(mode))
    override fun getType(uri: Uri) = "image/jpeg"

    /** 有的相机会先问名字和大小。 */
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val f = try { fileOf(uri) } catch (e: FileNotFoundException) { null }
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(cols).apply {
            if (f != null) addRow(cols.map { when (it) { OpenableColumns.DISPLAY_NAME -> f.name; OpenableColumns.SIZE -> f.length(); else -> null } })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
}
