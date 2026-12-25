package com.newmanhua.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.result.ActivityResult

/**
 * 直接拉起系统图片相册（MediaStore.Images），不使用 Photo Picker / ACTION_OPEN_DOCUMENT，
 * 避免部分国产 ROM 落到「文件管理 / 最近文件」而不是图片相册。
 */
fun albumPickIntent(context: Context, multiple: Boolean): Intent {
    val primary = Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).apply {
        type = "image/*"
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
    }
    // 极少数机型未注册 ACTION_PICK 图片库时回退到 GET_CONTENT + image/*
    return if (primary.resolveActivity(context.packageManager) != null) primary else Intent(Intent.ACTION_GET_CONTENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "image/*"
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
        putExtra(Intent.EXTRA_LOCAL_ONLY, true)
    }
}

/** 从相册选择结果中取回一张或多张图片 URI */
fun ActivityResult.pickedUris(): List<Uri> {
    val data = data ?: return emptyList()
    val clip = data.clipData
    if (clip != null) return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
    return listOfNotNull(data.data)
}
