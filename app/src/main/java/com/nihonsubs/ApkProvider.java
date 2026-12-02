package com.nihonsubs;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 只读的 APK 提供者（2026-12-03 新增）。
 *
 * 为什么要自己写一个：targetSdk 29+ 不允许直接给安装器传 file:// Uri（FileUriExposedException），
 * 必须走 content://。标准的解法是 androidx.core 的 FileProvider，但本工程是手工 aapt2+d8 打包、
 * 零第三方依赖，加 androidx 要改整条构建链，而框架自带的 ContentProvider 就够用 —— 20 行。
 *
 * 只暴露缓存目录 update/ 下的文件，其他路径一律拒绝。
 */
public class ApkProvider extends ContentProvider {

    static File apkDir(Context c) {
        File d = new File(c.getCacheDir(), "update");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode != null && !mode.contains("r")) throw new FileNotFoundException("只读");
        String name = uri.getLastPathSegment();
        if (name == null || name.contains("/") || name.contains("..")) {
            throw new FileNotFoundException("非法路径");
        }
        File dir = apkDir(getContext());
        File f = new File(dir, name);
        String base = dir.getAbsolutePath() + File.separator;
        if (!f.getAbsolutePath().startsWith(base) || !f.isFile()) {
            throw new FileNotFoundException("文件不存在：" + name);
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
