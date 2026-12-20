/*
 * Copyright (C) 2025-2026 AxionOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.axion.sandbox.io

import android.content.ContentProvider
import android.content.ContentValues
import android.content.ClipDescription
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.BaseColumns
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log

class VaultFileProvider : ContentProvider() {
    private val vaultManager: FileVaultManager? by lazy {
        context?.applicationContext?.let { FileVaultManager(it) }
    }

    private fun caller(): String = try {
        "${getCallingPackage() ?: "unknown"}/${Binder.getCallingUid()}"
    } catch (e: SecurityException) {
        "invalid/${Binder.getCallingUid()}"
    }

    override fun onCreate(): Boolean {
        context?.let {
            if (!VaultAccessController.isUnlocked()) FileVaultManager.clearDecryptedCache(it)
        }
        return true
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode != "r" || !VaultAccessController.isUnlocked()) {
            Log.w(TAG, "openFile denied caller=${caller()} uri=$uri mode=$mode")
            return null
        }

        val manager = vaultManager ?: return null
        val fileId = uri.lastPathSegment ?: return null
        val vaultFile = manager.getFileById(fileId) ?: run {
            Log.w(TAG, "openFile missing id=$fileId caller=${caller()} uri=$uri")
            return null
        }
        Log.i(TAG, "openFile caller=${caller()} id=$fileId mode=$mode mime=${vaultFile.mimeType} size=${vaultFile.size}")
        return manager.openDecryptedFile(vaultFile)
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? {
        val descriptor = openFile(uri, mode) ?: return null
        return AssetFileDescriptor(descriptor, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?): AssetFileDescriptor? {
        val type = getType(uri) ?: return null
        val matches = ClipDescription.compareMimeTypes(type, mimeTypeFilter)
        Log.i(TAG, "openTypedAssetFile caller=${caller()} uri=$uri filter=$mimeTypeFilter type=$type matches=$matches")
        if (!matches) return null
        return openAssetFile(uri, "r")
    }

    override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? {
        val type = getType(uri) ?: return null
        val matches = ClipDescription.compareMimeTypes(type, mimeTypeFilter)
        Log.i(TAG, "getStreamTypes caller=${caller()} uri=$uri filter=$mimeTypeFilter type=$type matches=$matches")
        return if (matches) arrayOf(type) else null
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor? {
        if (!VaultAccessController.isUnlocked()) {
            Log.w(TAG, "query denied locked caller=${caller()} uri=$uri projection=${projection?.contentToString()}")
            return null
        }

        val manager = vaultManager ?: return null
        val fileId = uri.lastPathSegment ?: return null
        val vaultFile = manager.getFileById(fileId) ?: run {
            Log.w(TAG, "query missing id=$fileId caller=${caller()} uri=$uri projection=${projection?.contentToString()}")
            return null
        }

        val columnNames = projection ?: arrayOf(
            BaseColumns._ID, OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        
        val cursor = MatrixCursor(columnNames, 1)
        val row = cursor.newRow()
        Log.i(TAG, "query caller=${caller()} id=$fileId projection=${columnNames.contentToString()} mime=${vaultFile.mimeType} size=${vaultFile.size}")

        for (column in columnNames) {
            when (column) {
                BaseColumns._ID -> row.add(1)
                OpenableColumns.DISPLAY_NAME, MediaStore.MediaColumns.DISPLAY_NAME -> row.add(vaultFile.name)
                OpenableColumns.SIZE, MediaStore.MediaColumns.SIZE -> row.add(vaultFile.size)
                MediaStore.MediaColumns.MIME_TYPE -> row.add(vaultFile.mimeType)
                MediaStore.MediaColumns.DATE_MODIFIED -> row.add(
                    if (vaultFile.added > 0L) vaultFile.added / 1000L else System.currentTimeMillis() / 1000L
                )
                else -> row.add(null)
            }
        }
        return cursor
    }

    override fun getType(uri: Uri): String? {
        if (!VaultAccessController.isUnlocked()) {
            Log.w(TAG, "getType denied locked caller=${caller()} uri=$uri")
            return null
        }

        val manager = vaultManager ?: return null
        val fileId = uri.lastPathSegment ?: return null
        return manager.getFileById(fileId)?.mimeType
    }

    private companion object {
        private const val TAG = "VaultFileProvider"
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0
}
