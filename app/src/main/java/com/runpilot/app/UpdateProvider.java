package com.runpilot.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * v3.22 应用内升级：把下载好的 APK 以 content:// 暴露给系统安装器。
 *
 * Android 7.0（API 24）起禁止把 file:// 传给外部 App（FileUriExposedException），
 * 安装必须走 content:// + FLAG_GRANT_READ_URI_PERMISSION。项目不依赖 androidx，
 * 所以这里手写一个最小 ContentProvider，只实现 openFile 一个方法。
 */
public class UpdateProvider extends ContentProvider {

    public static final String AUTHORITY = "com.runpilot.app.updateprovider";
    public static final String APK_NAME = "runpilot-update.apk";

    public static Uri apkUri() {
        return Uri.parse("content://" + AUTHORITY + "/" + APK_NAME);
    }

    /** 下载目标：应用私有 cache 目录，不需要任何存储权限。 */
    public static File downloadFile(android.content.Context ctx) {
        File dir = new File(ctx.getCacheDir(), "updates");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, APK_NAME);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File apk = downloadFile(getContext());
        if (!apk.exists() || apk.length() == 0) {
            throw new FileNotFoundException(apk.getAbsolutePath());
        }
        return ParcelFileDescriptor.open(apk, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        return 0;
    }
}
