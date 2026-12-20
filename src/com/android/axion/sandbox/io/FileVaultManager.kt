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

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.security.keymint.Algorithm
import android.hardware.security.keymint.BlockMode
import android.hardware.security.keymint.KeyParameter
import android.hardware.security.keymint.KeyParameterValue
import android.hardware.security.keymint.KeyPurpose
import android.hardware.security.keymint.PaddingMode
import android.hardware.security.keymint.Tag
import android.media.ExifInterface
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.security.KeyStore2
import android.security.KeyStoreException
import android.security.KeyStoreOperation
import android.security.KeyStoreSecurityLevel
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.keystore2.Domain
import android.system.keystore2.KeyDescriptor
import android.util.Log
import android.util.LruCache
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.SecureRandom
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object VaultAccessController {
    @Volatile
    private var unlocked = false

    fun unlock() {
        unlocked = true
    }

    fun lock(context: Context) {
        unlocked = false
        FileVaultManager.clearDecryptedCache(context)
    }

    fun isUnlocked(): Boolean = unlocked
}

class FileVaultManager(context: Context) {
    private val appContext: Context = context.applicationContext
    private val dbHelper: VaultDbHelper = VaultDbHelper.getInstance(appContext)

    companion object {
        private const val TAG = "FileVaultManager"
        private const val KEY_ALIAS = "ax_vault_master_key"
        private const val ALGORITHM = "AES/GCM/NoPadding"

        private const val BRIDGE_DIR_NAME = ".vault_bridge"
        private const val LEGACY_BRIDGE_DIR_NAME = "vault_bridge"
        private const val MEDIA_BRIDGE_DIR_NAME = "AxionVaultBridge"
        private const val MEDIA_BRIDGE_PREFIX = "vault_"

        private const val IV_SIZE = 12
        private const val GCM_TAG_SIZE = 16
        private const val GCM_TAG_BITS = 128
        private const val DEK_SIZE = 32
        private const val CHUNK_PLAIN_SIZE = 262_144 // 256 KiB per authenticated chunk
        private const val IO_BUFFER_SIZE = 65_536
        private const val THUMB_TARGET_PX = 360
        private const val THUMB_JPEG_QUALITY = 82
        private const val THUMB_RAM_CACHE_BYTES = 16 * 1024 * 1024 // 16 MiB bounded Bitmap cache
        private const val PROXY_CHUNK_CACHE_SLOTS = 4 // 1 MiB bounded window per active stream

        // AXVLT02 binary header:
        // [0..7]   MAGIC ("AXVLT02\0")
        // [8..11]  chunkPlainSize (Int BE)
        // [12..19] plainFileSize (Long BE)
        // [20..31] baseNonce (12B)
        // [32]     kekIvLen (1B)
        // [33..33+kekIvLen-1] kekIv
        // [..+2]   wrappedDekLen (UShort BE)
        // [..+len] wrappedDek (DEK wrapped by hardware KeyStore KEK)
        private val V2_MAGIC = byteArrayOf(
            'A'.code.toByte(), 'X'.code.toByte(), 'V'.code.toByte(), 'L'.code.toByte(),
            'T'.code.toByte(), '0'.code.toByte(), '2'.code.toByte(), 0
        )
        private const val V2_META_SIZE = 32 // MAGIC(8) + chunkSize(4) + plainSize(8) + baseNonce(12)
        private const val V2_DEK_PAYLOAD_SIZE = DEK_SIZE + 4 + 8 + IV_SIZE // 56B
        private const val V2_WRAPPED_DEK_SIZE = V2_DEK_PAYLOAD_SIZE + GCM_TAG_SIZE // 72B
        private const val V2_FIXED_HEADER_RESERVE = 32 + 1 + IV_SIZE + 2 + V2_WRAPPED_DEK_SIZE // 119B

        private val secureRandom = SecureRandom()
        private val keyInitLock = Any()
        @Volatile
        private var keyInitialized = false

        private val thumbnailCache = object : LruCache<String, Bitmap>(THUMB_RAM_CACHE_BYTES) {
            override fun sizeOf(key: String, value: Bitmap): Int =
                value.allocationByteCount.coerceAtLeast(1)
        }

        private val activeSessions = ConcurrentHashMap.newKeySet<VaultChunkReader>()
        private val fileMigrationLocks = ConcurrentHashMap<String, Any>()

        private val proxyThreadLock = Any()
        @Volatile
        private var proxyHandler: Handler? = null

        private fun getProxyHandler(): Handler {
            proxyHandler?.let { return it }
            synchronized(proxyThreadLock) {
                proxyHandler?.let { return it }
                val thread = HandlerThread("AxVaultProxy").apply {
                    isDaemon = true
                    start()
                }
                return Handler(thread.looper).also { proxyHandler = it }
            }
        }

        internal fun clearDecryptedCache(context: Context) {
            val appCtx = context.applicationContext
            revokeActiveSessions()
            thumbnailCache.evictAll()
            clearMediaBridge(appCtx)
            clearLegacyBridgeDirs(appCtx)
            File(appCtx.cacheDir, "thumb_cache").deleteRecursively()
            appCtx.cacheDir.listFiles { file ->
                file.name.startsWith("v_thumb_") || file.name.startsWith("vault_")
            }?.forEach { it.delete() }
        }

        internal fun revokeActiveSessions() {
            val snapshot = activeSessions.toList()
            activeSessions.clear()
            snapshot.forEach { session ->
                try {
                    session.close()
                } catch (_: Exception) {
                }
            }
        }

        private fun revokeSessionsForFile(fileId: String) {
            activeSessions.filter { it.fileId == fileId }.forEach { session ->
                activeSessions.remove(session)
                try {
                    session.close()
                } catch (_: Exception) {
                }
            }
        }

        private fun mediaBridgeRelativePath(mimeType: String): String {
            val directory = if (mimeType.startsWith("video/", true)) {
                Environment.DIRECTORY_MOVIES
            } else {
                Environment.DIRECTORY_PICTURES
            }
            return "$directory/$MEDIA_BRIDGE_DIR_NAME/"
        }

        private fun clearMediaBridge(context: Context) {
            deleteMediaBridgeRows(
                context,
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                mediaBridgeRelativePath("image/jpeg")
            )
            deleteMediaBridgeRows(
                context,
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                mediaBridgeRelativePath("video/mp4")
            )
            File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                MEDIA_BRIDGE_DIR_NAME
            ).deleteRecursively()
            File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                MEDIA_BRIDGE_DIR_NAME
            ).deleteRecursively()
        }

        private fun deleteMediaBridgeRows(context: Context, collection: Uri, relativePath: String) {
            try {
                val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND " +
                    "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
                val args = arrayOf(relativePath, "$MEDIA_BRIDGE_PREFIX%")
                context.contentResolver.delete(collection, selection, args)
            } catch (e: Exception) {
                Log.w(TAG, "deleteMediaBridgeRows failed path=$relativePath", e)
            }
        }

        private fun clearLegacyBridgeDirs(context: Context) {
            val roots = buildList {
                add(context.cacheDir)
                context.externalCacheDir?.let { add(it) }
                addAll(context.externalMediaDirs.filterNotNull())
            }
            roots.forEach { root ->
                File(root, BRIDGE_DIR_NAME).deleteRecursively()
                File(root, LEGACY_BRIDGE_DIR_NAME).deleteRecursively()
            }
        }

        private fun buildChunkNonce(baseNonce: ByteArray, chunkIndex: Long): ByteArray {
            val nonce = baseNonce.copyOf(IV_SIZE)
            var idx = chunkIndex
            for (i in 11 downTo 4) {
                nonce[i] = (nonce[i].toInt() xor (idx and 0xFFL).toInt()).toByte()
                idx = idx ushr 8
            }
            return nonce
        }

        private fun buildMeta32(chunkPlainSize: Int, plainFileSize: Long, baseNonce: ByteArray): ByteArray {
            val meta = ByteArray(V2_META_SIZE)
            System.arraycopy(V2_MAGIC, 0, meta, 0, V2_MAGIC.size)
            ByteBuffer.wrap(meta, 8, 12).apply {
                putInt(chunkPlainSize)
                putLong(plainFileSize)
            }
            System.arraycopy(baseNonce, 0, meta, 20, IV_SIZE)
            return meta
        }

        private fun preadFully(fd: FileDescriptor, dst: ByteArray, len: Int, fileOffset: Long): Int {
            var total = 0
            while (total < len) {
                val read = Os.pread(fd, dst, total, len - total, fileOffset + total)
                if (read <= 0) break
                total += read
            }
            return total
        }
    }

    private val vaultDir: File by lazy {
        File(appContext.filesDir, "vault").apply {
            if (!exists()) mkdirs()
            try {
                File(this, ".nomedia").createNewFile()
            } catch (_: Exception) {
            }
        }
    }

    private val thumbsDir: File by lazy {
        File(vaultDir, "thumbs").apply {
            if (!exists()) mkdirs()
        }
    }

    private val metadataFile: File by lazy { File(vaultDir, "metadata.json") }

    init {
        ensureKeyExists()
    }

    private fun ensureKeyExists() {
        if (keyInitialized) return
        synchronized(keyInitLock) {
            if (keyInitialized) return
            try {
                val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                if (!keyStore.containsAlias(KEY_ALIAS)) {
                    val keyGenerator = KeyGenerator.getInstance(
                        KeyProperties.KEY_ALGORITHM_AES,
                        "AndroidKeyStore"
                    )
                    keyGenerator.init(
                        KeyGenParameterSpec.Builder(
                            KEY_ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                        )
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .build()
                    )
                    keyGenerator.generateKey()
                }
                keyInitialized = true
            } catch (e: Exception) {
                Log.e(TAG, "ensureKeyExists failed", e)
            }
        }
    }

    private fun getSecretKey(): SecretKey? {
        return try {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        } catch (e: Exception) {
            Log.e(TAG, "getSecretKey failed", e)
            null
        }
    }

    private fun wrapDek(
        dek: ByteArray,
        chunkPlainSize: Int,
        plainFileSize: Long,
        baseNonce: ByteArray
    ): Pair<ByteArray, ByteArray>? {
        val kek = getSecretKey() ?: return null
        val payload = ByteArray(V2_DEK_PAYLOAD_SIZE)
        return try {
            System.arraycopy(dek, 0, payload, 0, DEK_SIZE)
            ByteBuffer.wrap(payload, DEK_SIZE, 12).apply {
                putInt(chunkPlainSize)
                putLong(plainFileSize)
            }
            System.arraycopy(baseNonce, 0, payload, DEK_SIZE + 12, IV_SIZE)

            val cipher = Cipher.getInstance(ALGORITHM)
            cipher.init(Cipher.ENCRYPT_MODE, kek)
            val iv = cipher.iv
            if (iv == null || iv.size != IV_SIZE) {
                throw IOException("Unexpected KEK IV length: ${iv?.size}")
            }
            val wrapped = cipher.doFinal(payload)
            iv to wrapped
        } finally {
            payload.fill(0)
        }
    }

    private fun unwrapDek(header: V2Header): ByteArray {
        val kek = getSecretKey() ?: throw IOException("Missing vault master key")
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(GCM_TAG_BITS, header.kekIv))
        val payload = cipher.doFinal(header.wrappedDek)
        if (payload.size != V2_DEK_PAYLOAD_SIZE) {
            payload.fill(0)
            throw IOException("Unexpected DEK payload size: ${payload.size}")
        }
        try {
            val bb = ByteBuffer.wrap(payload, DEK_SIZE, 12)
            val boundChunkSize = bb.int
            val boundPlainSize = bb.long
            var nonceMatch = true
            for (i in 0 until IV_SIZE) {
                if (payload[DEK_SIZE + 12 + i] != header.baseNonce[i]) {
                    nonceMatch = false
                }
            }
            if (boundChunkSize != header.chunkPlainSize ||
                boundPlainSize != header.plainFileSize ||
                !nonceMatch
            ) {
                throw IOException("V2 header metadata authentication mismatch")
            }
            return payload.copyOfRange(0, DEK_SIZE)
        } finally {
            payload.fill(0)
        }
    }

    private data class V2Header(
        val chunkPlainSize: Int,
        val plainFileSize: Long,
        val baseNonce: ByteArray,
        val kekIv: ByteArray,
        val wrappedDek: ByteArray,
        val dataStartOffset: Long
    )

    private fun readV2HeaderOrNull(fd: FileDescriptor): V2Header? {
        val meta = ByteArray(V2_META_SIZE + 1)
        if (preadFully(fd, meta, meta.size, 0L) < meta.size) return null
        for (i in V2_MAGIC.indices) {
            if (meta[i] != V2_MAGIC[i]) return null
        }
        val bb = ByteBuffer.wrap(meta, 8, 12)
        val chunkPlainSize = bb.int
        val plainFileSize = bb.long
        if (chunkPlainSize !in 4096..(16 * 1024 * 1024) || plainFileSize < 0L) {
            throw IOException("Corrupt V2 header parameters")
        }
        val baseNonce = meta.copyOfRange(20, 32)
        val kekIvLen = meta[32].toInt() and 0xFF
        if (kekIvLen !in 12..16) throw IOException("Invalid KEK IV length: $kekIvLen")

        val tailPrefix = ByteArray(kekIvLen + 2)
        if (preadFully(fd, tailPrefix, tailPrefix.size, 33L) != tailPrefix.size) {
            throw EOFException("Truncated V2 KEK header")
        }
        val kekIv = tailPrefix.copyOfRange(0, kekIvLen)
        val wrappedDekLen = ((tailPrefix[kekIvLen].toInt() and 0xFF) shl 8) or
            (tailPrefix[kekIvLen + 1].toInt() and 0xFF)
        if (wrappedDekLen != V2_WRAPPED_DEK_SIZE) {
            throw IOException("Invalid wrapped DEK length: $wrappedDekLen")
        }
        val wrappedPos = 33L + kekIvLen + 2L
        val wrappedDek = ByteArray(wrappedDekLen)
        if (preadFully(fd, wrappedDek, wrappedDekLen, wrappedPos) != wrappedDekLen) {
            throw EOFException("Truncated wrapped DEK")
        }
        return V2Header(
            chunkPlainSize = chunkPlainSize,
            plainFileSize = plainFileSize,
            baseNonce = baseNonce,
            kekIv = kekIv,
            wrappedDek = wrappedDek,
            dataStartOffset = wrappedPos + wrappedDekLen
        )
    }

    private fun readV2PlainSizeOrNull(file: File): Long? {
        if (file.length() < V2_FIXED_HEADER_RESERVE) return null
        var fd: FileDescriptor? = null
        return try {
            fd = Os.open(file.absolutePath, OsConstants.O_RDONLY, 0)
            val meta = ByteArray(20)
            if (preadFully(fd, meta, 20, 0L) != 20) return null
            for (i in V2_MAGIC.indices) {
                if (meta[i] != V2_MAGIC[i]) return null
            }
            ByteBuffer.wrap(meta, 12, 8).long.takeIf { it >= 0L }
        } catch (_: Exception) {
            null
        } finally {
            fd?.let { try { Os.close(it) } catch (_: Exception) {} }
        }
    }

    private fun encryptStreamToV2File(input: InputStream, destFile: File): Long {
        val tempFile = File(destFile.parentFile, "${destFile.name}.tmp")
        val dek = ByteArray(DEK_SIZE)
        val baseNonce = ByteArray(IV_SIZE)
        secureRandom.nextBytes(dek)
        secureRandom.nextBytes(baseNonce)

        var succeeded = false
        try {
            RandomAccessFile(tempFile, "rw").use { raf ->
                raf.setLength(0L)
                raf.write(ByteArray(V2_FIXED_HEADER_RESERVE))

                val dekSpec = SecretKeySpec(dek, "AES")
                val cipher = Cipher.getInstance(ALGORITHM)
                val plainBuf = ByteArray(CHUNK_PLAIN_SIZE)
                val cipherOutBuf = ByteArray(CHUNK_PLAIN_SIZE + GCM_TAG_SIZE)

                // Read stream into chunks while peeking 1 byte ahead to tag the final chunk,
                // wait: chunk AAD embeds plainFileSize via meta32 ONLY if plainFileSize is known,
                // OR we commit metaPrefix = MAGIC(8) || chunkSize(4) || baseNonce(12) (24B) in chunk AAD
                // and verify final chunk `isFinal = 1` + exact plainFileSize at header offset 0!
                var totalPlain = 0L
                var chunkIndex = 0L
                var carryByte = input.read()

                if (carryByte == -1) {
                    // Empty 0-byte file: write single authenticated 0-byte final chunk
                    val nonce = buildChunkNonce(baseNonce, 0L)
                    val aad = buildStreamChunkAad(CHUNK_PLAIN_SIZE, baseNonce, 0L, true)
                    cipher.init(Cipher.ENCRYPT_MODE, dekSpec, GCMParameterSpec(GCM_TAG_BITS, nonce))
                    cipher.updateAAD(aad)
                    val outLen = cipher.doFinal(plainBuf, 0, 0, cipherOutBuf, 0)
                    raf.write(cipherOutBuf, 0, outLen)
                } else {
                    while (carryByte != -1) {
                        plainBuf[0] = carryByte.toByte()
                        var filled = 1
                        while (filled < CHUNK_PLAIN_SIZE) {
                            val r = input.read(plainBuf, filled, CHUNK_PLAIN_SIZE - filled)
                            if (r == -1) break
                            filled += r
                        }
                        carryByte = if (filled == CHUNK_PLAIN_SIZE) input.read() else -1
                        val isFinal = (carryByte == -1)

                        val nonce = buildChunkNonce(baseNonce, chunkIndex)
                        val aad = buildStreamChunkAad(CHUNK_PLAIN_SIZE, baseNonce, chunkIndex, isFinal)
                        cipher.init(Cipher.ENCRYPT_MODE, dekSpec, GCMParameterSpec(GCM_TAG_BITS, nonce))
                        cipher.updateAAD(aad)
                        val outLen = cipher.doFinal(plainBuf, 0, filled, cipherOutBuf, 0)
                        raf.write(cipherOutBuf, 0, outLen)

                        totalPlain += filled
                        chunkIndex++
                    }
                }

                plainBuf.fill(0)

                val (kekIv, wrappedDek) = wrapDek(dek, CHUNK_PLAIN_SIZE, totalPlain, baseNonce)
                    ?: throw IOException("Failed to wrap DEK")
                if (kekIv.size != IV_SIZE || wrappedDek.size != V2_WRAPPED_DEK_SIZE) {
                    throw IOException("Unexpected wrapped DEK envelope size")
                }

                val headerBytes = ByteArray(V2_FIXED_HEADER_RESERVE)
                val meta32 = buildMeta32(CHUNK_PLAIN_SIZE, totalPlain, baseNonce)
                System.arraycopy(meta32, 0, headerBytes, 0, V2_META_SIZE)
                headerBytes[32] = kekIv.size.toByte()
                System.arraycopy(kekIv, 0, headerBytes, 33, kekIv.size)
                headerBytes[45] = ((wrappedDek.size ushr 8) and 0xFF).toByte()
                headerBytes[46] = (wrappedDek.size and 0xFF).toByte()
                System.arraycopy(wrappedDek, 0, headerBytes, 47, wrappedDek.size)

                raf.seek(0L)
                raf.write(headerBytes)
                raf.fd.sync()

                if (!tempFile.renameTo(destFile)) {
                    throw IOException("Atomic rename failed for ${destFile.name}")
                }
                succeeded = true
                return totalPlain
            }
        } finally {
            dek.fill(0)
            if (!succeeded) {
                tempFile.delete()
            }
        }
    }

    private class VaultChunkReader(
        val fileId: String,
        private val fd: FileDescriptor,
        private val header: V2Header,
        private val dek: ByteArray
    ) : Closeable {
        private val lock = Any()
        private val closed = AtomicBoolean(false)
        private val dekSpec = SecretKeySpec(dek, "AES")
        private val cipher = Cipher.getInstance(ALGORITHM)
        private val cipherScratch = ByteArray(header.chunkPlainSize + GCM_TAG_SIZE)

        private val chunkCache = object : LinkedHashMap<Long, ByteArray>(
            PROXY_CHUNK_CACHE_SLOTS + 1,
            0.75f,
            true
        ) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean {
                if (size > PROXY_CHUNK_CACHE_SLOTS) {
                    eldest?.value?.fill(0)
                    return true
                }
                return false
            }
        }

        val plainSize: Long get() = header.plainFileSize

        fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
            if (length == 0) return 0
            if (offset < 0L || dstOffset < 0 || length < 0 || dstOffset + length > dst.size) {
                throw IndexOutOfBoundsException("Invalid readAt bounds offset=$offset len=$length")
            }
            synchronized(lock) {
                if (closed.get() || !VaultAccessController.isUnlocked()) {
                    throw IOException("Vault session closed or locked")
                }
                if (header.plainFileSize == 0L) {
                    // Verify 0-byte authenticity chunk once
                    getOrDecryptChunkLocked(0L)
                    return -1
                }
                if (offset >= header.plainFileSize) return -1

                val toRead = minOf(length.toLong(), header.plainFileSize - offset).toInt()
                var copied = 0
                val chunkSize = header.chunkPlainSize.toLong()
                while (copied < toRead) {
                    val curPos = offset + copied
                    val chunkIdx = curPos / chunkSize
                    val inChunk = (curPos % chunkSize).toInt()
                    val plainChunk = getOrDecryptChunkLocked(chunkIdx)
                    val avail = minOf(plainChunk.size - inChunk, toRead - copied)
                    if (avail <= 0) break
                    System.arraycopy(plainChunk, inChunk, dst, dstOffset + copied, avail)
                    copied += avail
                }
                return if (copied == 0) -1 else copied
            }
        }

        private fun getOrDecryptChunkLocked(chunkIdx: Long): ByteArray {
            chunkCache[chunkIdx]?.let { return it }

            val chunkPlainSize = header.chunkPlainSize
            val totalChunks = if (header.plainFileSize == 0L) 1L
            else (header.plainFileSize + chunkPlainSize - 1L) / chunkPlainSize

            if (chunkIdx < 0L || chunkIdx >= totalChunks) {
                throw IOException("Chunk index out of range: $chunkIdx / $totalChunks")
            }

            val isFinal = (chunkIdx == totalChunks - 1L)
            val expectedPlainLen = if (header.plainFileSize == 0L) {
                0
            } else if (!isFinal) {
                chunkPlainSize
            } else {
                (header.plainFileSize - chunkIdx * chunkPlainSize).toInt()
            }
            val expectedCipherLen = expectedPlainLen + GCM_TAG_SIZE
            val diskOffset = header.dataStartOffset +
                chunkIdx * (chunkPlainSize.toLong() + GCM_TAG_SIZE.toLong())

            val got = preadFully(fd, cipherScratch, expectedCipherLen, diskOffset)
            if (got != expectedCipherLen) {
                throw EOFException("Truncated vault chunk $chunkIdx: got $got expected $expectedCipherLen")
            }

            val nonce = buildChunkNonce(header.baseNonce, chunkIdx)
            val aad = buildStreamChunkAad(chunkPlainSize, header.baseNonce, chunkIdx, isFinal)
            cipher.init(Cipher.DECRYPT_MODE, dekSpec, GCMParameterSpec(GCM_TAG_BITS, nonce))
            cipher.updateAAD(aad)
            val plain = cipher.doFinal(cipherScratch, 0, expectedCipherLen)
            if (plain.size != expectedPlainLen) {
                plain.fill(0)
                throw IOException("Chunk plain size mismatch on chunk $chunkIdx")
            }
            chunkCache[chunkIdx] = plain
            return plain
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            activeSessions.remove(this)
            synchronized(lock) {
                dek.fill(0)
                cipherScratch.fill(0)
                chunkCache.values.forEach { it.fill(0) }
                chunkCache.clear()
                try {
                    Os.close(fd)
                } catch (_: Exception) {
                }
            }
        }
    }

    private class ReaderInputStream(
        private val reader: VaultChunkReader,
        private val closeReaderOnClose: Boolean = true
    ) : InputStream() {
        private var pos = 0L
        private var markPos = 0L
        private val single = ByteArray(1)

        override fun read(): Int {
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val n = reader.readAt(pos, b, off, len)
            if (n > 0) pos += n
            return n
        }

        override fun skip(n: Long): Long {
            if (n <= 0L) return 0L
            val avail = (reader.plainSize - pos).coerceAtLeast(0L)
            val skipped = minOf(n, avail)
            pos += skipped
            return skipped
        }

        override fun available(): Int =
            (reader.plainSize - pos).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

        override fun markSupported(): Boolean = true

        override fun mark(readlimit: Int) {
            markPos = pos
        }

        override fun reset() {
            pos = markPos
        }

        override fun close() {
            if (closeReaderOnClose) {
                reader.close()
            }
        }
    }

    private fun openChunkReader(vaultFile: VaultFile): VaultChunkReader? {
        if (!VaultAccessController.isUnlocked()) return null
        if (!ensureMigratedToV2(vaultFile)) return null

        var fd: FileDescriptor? = null
        var dek: ByteArray? = null
        return try {
            val openedFd = Os.open(vaultFile.file.absolutePath, OsConstants.O_RDONLY, 0)
            fd = openedFd
            val header = readV2HeaderOrNull(openedFd)
                ?: throw IOException("Missing V2 header after migration for ${vaultFile.id}")
            val unwrappedDek = unwrapDek(header)
            dek = unwrappedDek
            val reader = VaultChunkReader(vaultFile.id, openedFd, header, unwrappedDek)
            activeSessions.add(reader)
            if (!VaultAccessController.isUnlocked()) {
                reader.close()
                return null
            }
            fd = null
            dek = null
            reader
        } catch (e: Exception) {
            Log.w(TAG, "openChunkReader failed id=${vaultFile.id}", e)
            dek?.fill(0)
            fd?.let { try { Os.close(it) } catch (_: Exception) {} }
            null
        }
    }

    private fun ensureMigratedToV2(vaultFile: VaultFile): Boolean {
        val file = vaultFile.file
        if (!file.exists()) return false
        if (readV2PlainSizeOrNull(file) != null) return true

        val lock = fileMigrationLocks.computeIfAbsent(vaultFile.id) { Any() }
        return try {
            synchronized(lock) {
                if (readV2PlainSizeOrNull(file) != null) return@synchronized true
                migrateLegacyV1FileLocked(vaultFile)
            }
        } finally {
            fileMigrationLocks.remove(vaultFile.id, lock)
        }
    }

    private fun migrateLegacyV1FileLocked(vaultFile: VaultFile): Boolean {
        Log.i(TAG, "Upgrading legacy V1 vault file to AXVLT02 id=${vaultFile.id}")
        val migFile = File(vaultDir, "${vaultFile.id}.v2mig")
        return try {
            LegacyV1DecryptInputStream(vaultFile.file).use { v1In ->
                val exactSize = encryptStreamToV2File(v1In, migFile)
                if (!migFile.renameTo(vaultFile.file)) {
                    throw IOException("Failed to swap migrated V2 file id=${vaultFile.id}")
                }
                dbHelper.updateFileSize(vaultFile.id, exactSize)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "migrateLegacyV1FileLocked failed id=${vaultFile.id}", e)
            migFile.delete()
            false
        }
    }

    private inner class LegacyV1DecryptInputStream(file: File) : InputStream() {
        private val fis = FileInputStream(file)
        private var operation: KeyStoreOperation? = null
        private var finished = false
        private var closed = false
        private val cipherBuf = ByteArray(IO_BUFFER_SIZE)
        private var plainChunk: ByteArray = ByteArray(0)
        private var plainPos = 0
        private val single = ByteArray(1)

        init {
            try {
                val iv = ByteArray(IV_SIZE)
                if (readFullyFromStream(fis, iv) != IV_SIZE) {
                    throw EOFException("Short V1 IV")
                }
                operation = createLegacyDecryptOperation(iv)
            } catch (t: Throwable) {
                close()
                throw t
            }
        }

        override fun read(): Int {
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (plainPos >= plainChunk.size) {
                if (finished) return -1
                val op = operation ?: throw IOException("V1 operation closed")
                val r = fis.read(cipherBuf)
                if (r == -1) {
                    plainChunk = op.finish(null, null) ?: ByteArray(0)
                    finished = true
                    plainPos = 0
                    if (plainChunk.isEmpty()) return -1
                } else {
                    val inputSlice = if (r == cipherBuf.size) cipherBuf else cipherBuf.copyOf(r)
                    plainChunk = op.update(inputSlice) ?: ByteArray(0)
                    plainPos = 0
                }
            }
            val avail = minOf(len, plainChunk.size - plainPos)
            System.arraycopy(plainChunk, plainPos, b, off, avail)
            plainPos += avail
            return avail
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                if (!finished) {
                    operation?.abort()
                }
            } catch (e: KeyStoreException) {
                Log.w(TAG, "V1 operation abort failed", e)
            } finally {
                operation = null
                plainChunk.fill(0)
                try {
                    fis.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun createLegacyDecryptOperation(iv: ByteArray): KeyStoreOperation {
        val descriptor = KeyDescriptor().apply {
            domain = Domain.APP
            nspace = KeyProperties.NAMESPACE_APPLICATION.toLong()
            alias = KEY_ALIAS
            blob = null
        }
        val entry = KeyStore2.getInstance().getKeyEntry(descriptor)
        val securityLevel = entry.iSecurityLevel
            ?: throw IllegalStateException("Missing vault key security level")
        val parameters = listOf(
            keyParameter(Tag.PURPOSE, KeyParameterValue.keyPurpose(KeyPurpose.DECRYPT)),
            keyParameter(Tag.ALGORITHM, KeyParameterValue.algorithm(Algorithm.AES)),
            keyParameter(Tag.BLOCK_MODE, KeyParameterValue.blockMode(BlockMode.GCM)),
            keyParameter(Tag.PADDING, KeyParameterValue.paddingMode(PaddingMode.NONE)),
            keyParameter(Tag.NONCE, KeyParameterValue.blob(iv)),
            keyParameter(Tag.MAC_LENGTH, KeyParameterValue.integer(GCM_TAG_BITS))
        )
        return KeyStoreSecurityLevel(securityLevel).createOperation(entry.metadata.key, parameters)
    }

    private fun keyParameter(tag: Int, value: KeyParameterValue): KeyParameter =
        KeyParameter().apply {
            this.tag = tag
            this.value = value
        }

    internal fun openDecryptedFile(vaultFile: VaultFile): ParcelFileDescriptor? {
        if (!VaultAccessController.isUnlocked()) {
            Log.w(TAG, "openDecryptedFile denied locked id=${vaultFile.id}")
            return null
        }

        val reader = openChunkReader(vaultFile) ?: return null
        val storageManager = appContext.getSystemService(StorageManager::class.java)
        if (storageManager != null) {
            try {
                return storageManager.openProxyFileDescriptor(
                    ParcelFileDescriptor.MODE_READ_ONLY,
                    object : ProxyFileDescriptorCallback() {
                        override fun onGetSize(): Long {
                            if (!VaultAccessController.isUnlocked()) {
                                throw ErrnoException("onGetSize", OsConstants.EBADF)
                            }
                            return reader.plainSize
                        }

                        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                            if (offset < 0L) throw ErrnoException("onRead", OsConstants.EINVAL)
                            if (size <= 0) return 0
                            return try {
                                val readLen = minOf(size, data.size)
                                val n = reader.readAt(offset, data, 0, readLen)
                                if (n < 0) 0 else n
                            } catch (e: Exception) {
                                Log.w(TAG, "Proxy onRead failed id=${vaultFile.id} off=$offset", e)
                                throw ErrnoException(
                                    "onRead",
                                    if (!VaultAccessController.isUnlocked()) OsConstants.EBADF else OsConstants.EIO
                                )
                            }
                        }

                        override fun onRelease() {
                            reader.close()
                        }
                    },
                    getProxyHandler()
                )
            } catch (e: Exception) {
                Log.w(TAG, "openProxyFileDescriptor failed, falling back to unlinked fd", e)
            }
        }

        return openUnlinkedFallbackFd(reader)
    }

    private fun openUnlinkedFallbackFd(reader: VaultChunkReader): ParcelFileDescriptor? {
        val tempFile = File.createTempFile("vault_", ".tmp", appContext.cacheDir)
        var writer: ParcelFileDescriptor? = null
        var readerPfd: ParcelFileDescriptor? = null
        return try {
            reader.use { chunkReader ->
                val outPfd = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_WRITE)
                writer = outPfd
                if (!tempFile.delete()) return null
                val inPfd = ParcelFileDescriptor.dup(outPfd.fileDescriptor)
                readerPfd = inPfd
                ParcelFileDescriptor.AutoCloseOutputStream(outPfd).use { out ->
                    writer = null
                    ReaderInputStream(chunkReader, closeReaderOnClose = false).copyTo(out, IO_BUFFER_SIZE)
                    out.flush()
                }
                if (!VaultAccessController.isUnlocked()) return null
                Os.lseek(inPfd.fileDescriptor, 0, OsConstants.SEEK_SET)
                readerPfd = null
                inPfd
            }
        } catch (e: Exception) {
            Log.w(TAG, "openUnlinkedFallbackFd failed", e)
            null
        } finally {
            tempFile.delete()
            writer?.close()
            readerPfd?.close()
        }
    }

    fun migrateLegacyIfNeeded() {
        if (!metadataFile.exists()) return
        try {
            val key = getSecretKey() ?: return
            val cipher = Cipher.getInstance(ALGORITHM)
            val json = FileInputStream(metadataFile).use { fis ->
                val iv = ByteArray(IV_SIZE)
                if (readFullyFromStream(fis, iv) != IV_SIZE) return
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                val decrypted = cipher.doFinal(fis.readBytes())
                JSONObject(String(decrypted, Charsets.UTF_8))
            }
            val keys = json.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val entry = json.optJSONObject(id) ?: continue
                dbHelper.insertFile(
                    id,
                    entry.optString("name", "Unknown"),
                    entry.optLong("size", 0L),
                    entry.optString("mime", "application/octet-stream"),
                    entry.optString("path", null)
                )
            }
            metadataFile.renameTo(File(vaultDir, "metadata.json.migrated"))
        } catch (_: Exception) {
            metadataFile.delete()
        }
    }

    fun importFile(uri: Uri): Boolean {
        return try {
            val originalName = getFileName(uri) ?: "file_${System.currentTimeMillis()}"
            val mimeType = resolveMimeType(originalName, uri)
            val fileId = UUID.randomUUID().toString()
            val destFile = File(vaultDir, "$fileId.bin")
            val originalPath = getFilePathFromUri(uri)

            val plainSize = appContext.contentResolver.openInputStream(uri)?.use { input ->
                encryptStreamToV2File(input, destFile)
            } ?: return false

            dbHelper.insertFile(fileId, originalName, plainSize, mimeType, originalPath)

            // Pre-generate encrypted persistent thumbnail while file is hot in page cache
            if (mimeType.startsWith("image/", true) || mimeType.startsWith("video/", true)) {
                val vf = VaultFile(fileId, originalName, plainSize, mimeType, originalPath, destFile)
                try {
                    if (mimeType.startsWith("video/", true)) {
                        decryptToVideoThumbnail(vf)
                    } else {
                        decryptToBitmap(vf)
                    }
                } catch (_: Exception) {
                }
            }

            cleanupOriginal(uri, originalPath)
            true
        } catch (e: Exception) {
            Log.e(TAG, "importFile failed uri=$uri", e)
            false
        }
    }

    private fun resolveMimeType(name: String, uri: Uri): String {
        return when {
            name.endsWith(".apk", true) -> "application/vnd.android.package-archive"
            name.endsWith(".pdf", true) -> "application/pdf"
            else -> appContext.contentResolver.getType(uri)
                ?: name.substringAfterLast('.', "")
                    .lowercase()
                    .takeIf { it.isNotEmpty() }
                    ?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
                ?: "application/octet-stream"
        }
    }

    private fun cleanupOriginal(uri: Uri, path: String?) {
        try {
            val safDeleted = try {
                DocumentsContract.deleteDocument(appContext.contentResolver, uri)
            } catch (_: Exception) {
                false
            }
            if (!safDeleted && path != null) {
                val file = File(path)
                if (file.exists() && file.delete()) {
                    appContext.contentResolver.delete(
                        MediaStore.Files.getContentUri("external"),
                        "_data=?",
                        arrayOf(path)
                    )
                }
            }
        } catch (_: Exception) {
        }
    }

    fun restoreFiles(vaultFiles: List<VaultFile>): Int {
        var count = 0
        vaultFiles.forEach { if (restoreFile(it)) count++ }
        return count
    }

    fun restoreFile(vaultFile: VaultFile): Boolean {
        if (!VaultAccessController.isUnlocked()) return false

        val desiredTarget = if (!vaultFile.originalPath.isNullOrEmpty()) {
            val originalFile = File(vaultFile.originalPath)
            originalFile.parentFile?.mkdirs()
            originalFile
        } else {
            val restoreDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Vault_Restored"
            ).apply { if (!exists()) mkdirs() }
            File(restoreDir, vaultFile.name)
        }

        val targetFile = resolveUniqueRestoreFile(desiredTarget)
        val tempTarget = File(targetFile.parentFile, ".${targetFile.name}.axrestore_${UUID.randomUUID()}")

        val reader = openChunkReader(vaultFile) ?: return false
        return try {
            reader.use { chunkReader ->
                FileOutputStream(tempTarget).use { output ->
                    ReaderInputStream(chunkReader, closeReaderOnClose = false).copyTo(output, IO_BUFFER_SIZE)
                    output.flush()
                    output.fd.sync()
                }
            }
            if (!tempTarget.renameTo(targetFile)) {
                throw IOException("Failed to finalize restored file ${targetFile.absolutePath}")
            }
            MediaScannerConnection.scanFile(
                appContext,
                arrayOf(targetFile.absolutePath),
                arrayOf(vaultFile.mimeType),
                null
            )
            try {
                appContext.sendBroadcast(
                    Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE).apply {
                        data = Uri.fromFile(targetFile)
                    }
                )
            } catch (_: Exception) {
            }
            deleteFile(vaultFile)
            true
        } catch (e: Exception) {
            Log.e(TAG, "restoreFile failed id=${vaultFile.id}", e)
            tempTarget.delete()
            false
        }
    }

    private fun resolveUniqueRestoreFile(desired: File): File {
        if (!desired.exists()) return desired
        val parent = desired.parentFile ?: return desired
        val dot = desired.name.lastIndexOf('.')
        val stem = if (dot > 0) desired.name.substring(0, dot) else desired.name
        val ext = if (dot > 0) desired.name.substring(dot) else ""
        var idx = 1
        while (idx < 10_000) {
            val candidate = File(parent, "$stem ($idx)$ext")
            if (!candidate.exists()) return candidate
            idx++
        }
        return File(parent, "${stem}_${System.currentTimeMillis()}$ext")
    }

    fun deleteFiles(vaultFiles: List<VaultFile>) {
        vaultFiles.forEach { deleteFile(it) }
    }

    fun deleteFile(vaultFile: VaultFile): Boolean {
        revokeSessionsForFile(vaultFile.id)
        dbHelper.deleteFile(vaultFile.id)
        thumbnailCache.remove(vaultFile.id)
        thumbnailCache.remove("${vaultFile.id}_v")
        encryptedThumbFile(vaultFile.id).delete()
        File(appContext.cacheDir, "thumb_cache/${vaultFile.id}").delete()
        File(appContext.cacheDir, "thumb_cache/${vaultFile.id}_v").delete()
        return vaultFile.file.delete()
    }

    fun getFileById(id: String): VaultFile? {
        val entry = dbHelper.getFileById(id) ?: return null
        val binFile = File(vaultDir, "${entry.id}.bin")
        return if (binFile.exists()) attachFile(entry, binFile) else null
    }

    fun getVaultFiles(): List<VaultFile> {
        val dbFiles = dbHelper.getAllFiles()
        val binFiles = vaultDir.listFiles { f -> f.extension == "bin" }
            ?.associateBy { it.nameWithoutExtension } ?: emptyMap()
        return dbFiles.mapNotNull { entry ->
            val binFile = binFiles[entry.id]
            if (binFile != null) {
                attachFile(entry, binFile)
            } else {
                encryptedThumbFile(entry.id).delete()
                dbHelper.deleteFile(entry.id)
                null
            }
        }
    }

    private fun attachFile(entry: VaultFile, file: File): VaultFile {
        val exactSize = readV2PlainSizeOrNull(file)
            ?: (file.length() - IV_SIZE - GCM_TAG_SIZE).coerceAtLeast(0L)
        if (exactSize != entry.size) {
            dbHelper.updateFileSize(entry.id, exactSize)
        }
        return entry.copy(size = exactSize, file = file)
    }

    private fun encryptedThumbFile(fileId: String): File = File(thumbsDir, "$fileId.tbin")

    private fun loadEncryptedThumbnail(fileId: String, cacheKey: String): Bitmap? {
        val tFile = encryptedThumbFile(fileId)
        if (!tFile.exists()) return null
        var fd: FileDescriptor? = null
        var dek: ByteArray? = null
        return try {
            val openedFd = Os.open(tFile.absolutePath, OsConstants.O_RDONLY, 0)
            fd = openedFd
            val header = readV2HeaderOrNull(openedFd) ?: return null
            val unwrappedDek = unwrapDek(header)
            dek = unwrappedDek
            val reader = VaultChunkReader("${fileId}_thumb", openedFd, header, unwrappedDek)
            fd = null
            dek = null
            reader.use { chunkReader ->
                ReaderInputStream(chunkReader, closeReaderOnClose = false).use { stream ->
                    BitmapFactory.decodeStream(stream)?.also { bmp ->
                        thumbnailCache.put(cacheKey, bmp)
                    }
                }
            }
        } catch (_: Exception) {
            tFile.delete()
            null
        } finally {
            dek?.fill(0)
            fd?.let { try { Os.close(it) } catch (_: Exception) {} }
        }
    }

    private fun saveEncryptedThumbnail(fileId: String, bitmap: Bitmap) {
        try {
            val jpegBytes = ByteArrayOutputStream(24 * 1024).use { bos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, THUMB_JPEG_QUALITY, bos)
                bos.toByteArray()
            }
            ByteArrayInputStream(jpegBytes).use { bais ->
                encryptStreamToV2File(bais, encryptedThumbFile(fileId))
            }
        } catch (e: Exception) {
            Log.w(TAG, "saveEncryptedThumbnail failed id=$fileId", e)
        }
    }

    fun peekCachedThumbnail(fileId: String, isVideo: Boolean): Bitmap? =
        thumbnailCache.get(if (isVideo) "${fileId}_v" else fileId)

    fun decryptToBitmap(vaultFile: VaultFile): Bitmap? {
        if (!VaultAccessController.isUnlocked()) return null
        thumbnailCache.get(vaultFile.id)?.let { return it }
        loadEncryptedThumbnail(vaultFile.id, vaultFile.id)?.let { return it }

        val reader = openChunkReader(vaultFile) ?: return null
        return try {
            reader.use { chunkReader ->
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                ReaderInputStream(chunkReader, closeReaderOnClose = false).use { stream ->
                    BitmapFactory.decodeStream(stream, null, boundsOpts)
                }
                if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

                val rotationDegrees = ReaderInputStream(chunkReader, closeReaderOnClose = false).use { stream ->
                    readExifRotationDegrees(stream)
                }

                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = calculateInSampleSize(
                        boundsOpts.outWidth,
                        boundsOpts.outHeight,
                        THUMB_TARGET_PX,
                        THUMB_TARGET_PX
                    )
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }

                val decoded = ReaderInputStream(chunkReader, closeReaderOnClose = false).use { stream ->
                    BitmapFactory.decodeStream(stream, null, decodeOpts)
                } ?: return null

                val finalThumb = normalizeThumbnailBitmap(decoded, rotationDegrees, THUMB_TARGET_PX)
                if (VaultAccessController.isUnlocked()) {
                    thumbnailCache.put(vaultFile.id, finalThumb)
                    saveEncryptedThumbnail(vaultFile.id, finalThumb)
                }
                finalThumb
            }
        } catch (e: Exception) {
            Log.w(TAG, "decryptToBitmap failed id=${vaultFile.id}", e)
            null
        }
    }

    fun decryptToVideoThumbnail(vaultFile: VaultFile): Bitmap? {
        if (!VaultAccessController.isUnlocked()) return null
        val cacheKey = "${vaultFile.id}_v"
        thumbnailCache.get(cacheKey)?.let { return it }
        loadEncryptedThumbnail(vaultFile.id, cacheKey)?.let { return it }

        val reader = openChunkReader(vaultFile) ?: return null
        return try {
            reader.use { chunkReader ->
                val dataSource = object : MediaDataSource() {
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                        if (size == 0) return 0
                        return try {
                            chunkReader.readAt(position, buffer, offset, size)
                        } catch (_: Exception) {
                            -1
                        }
                    }

                    override fun getSize(): Long = chunkReader.plainSize

                    override fun close() {}
                }

                val retriever = MediaMetadataRetriever()
                val frame = try {
                    retriever.setDataSource(dataSource)
                    retriever.getScaledFrameAtTime(
                        1_000_000L,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        THUMB_TARGET_PX,
                        THUMB_TARGET_PX
                    ) ?: retriever.getFrameAtTime(
                        0L,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    )?.let { raw -> normalizeThumbnailBitmap(raw, 0, THUMB_TARGET_PX) }
                } finally {
                    try {
                        retriever.close()
                    } catch (_: Exception) {
                        retriever.release()
                    }
                }

                if (frame != null && VaultAccessController.isUnlocked()) {
                    thumbnailCache.put(cacheKey, frame)
                    saveEncryptedThumbnail(vaultFile.id, frame)
                }
                frame
            }
        } catch (e: Exception) {
            Log.w(TAG, "decryptToVideoThumbnail failed id=${vaultFile.id}", e)
            null
        }
    }

    private fun readExifRotationDegrees(stream: InputStream): Int {
        return try {
            when (ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun calculateInSampleSize(width: Int, height: Int, reqW: Int, reqH: Int): Int {
        var sample = 1
        val maxSide = maxOf(width, height)
        val reqMax = maxOf(reqW, reqH)
        while ((maxSide / (sample * 2)) >= reqMax) {
            sample *= 2
        }
        return sample
    }

    private fun normalizeThumbnailBitmap(src: Bitmap, rotationDegrees: Int, maxEdgePx: Int): Bitmap {
        val maxDim = maxOf(src.width, src.height)
        val scale = if (maxDim > maxEdgePx) maxEdgePx.toFloat() / maxDim.toFloat() else 1f
        if (rotationDegrees == 0 && scale >= 0.999f) return src

        val matrix = Matrix().apply {
            if (scale < 0.999f) postScale(scale, scale)
            if (rotationDegrees != 0) postRotate(rotationDegrees.toFloat())
        }
        val transformed = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        if (transformed !== src) {
            src.recycle()
        }
        return transformed
    }

    private fun getFileName(uri: Uri): String? {
        if (uri.scheme == "content") {
            try {
                appContext.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index != -1) {
                            cursor.getString(index)?.takeIf { it.isNotBlank() }?.let { return it }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return uri.path?.let { File(it).name }?.takeIf { it.isNotBlank() }
    }

    private fun getFilePathFromUri(uri: Uri): String? {
        if (uri.scheme != "content") return uri.path
        return try {
            appContext.contentResolver.query(uri, arrayOf("_data"), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex("_data")
                    if (index != -1) cursor.getString(index) else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private class VaultDbHelper private constructor(context: Context) :
        SQLiteOpenHelper(context, "vault.db", null, 1) {

        companion object {
            @Volatile
            private var instance: VaultDbHelper? = null

            fun getInstance(context: Context): VaultDbHelper {
                instance?.let { return it }
                return synchronized(this) {
                    instance ?: VaultDbHelper(context.applicationContext).also {
                        it.setWriteAheadLoggingEnabled(true)
                        instance = it
                    }
                }
            }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE files (" +
                    "id TEXT PRIMARY KEY, " +
                    "name TEXT, " +
                    "size INTEGER, " +
                    "mime TEXT, " +
                    "path TEXT, " +
                    "added INTEGER)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}

        fun insertFile(id: String, name: String, size: Long, mime: String, path: String?) {
            val values = ContentValues().apply {
                put("id", id)
                put("name", name)
                put("size", size)
                put("mime", mime)
                put("path", path)
                put("added", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict("files", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }

        fun getFileById(id: String): VaultFile? {
            readableDatabase.query(
                "files",
                arrayOf("id", "name", "size", "mime", "path", "added"),
                "id=?",
                arrayOf(id),
                null,
                null,
                null
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    return VaultFile(
                        cursor.getString(0),
                        cursor.getString(1),
                        cursor.getLong(2),
                        cursor.getString(3),
                        cursor.getString(4),
                        File(""),
                        cursor.getLong(5)
                    )
                }
            }
            return null
        }

        fun getAllFiles(): List<VaultFile> {
            val list = mutableListOf<VaultFile>()
            readableDatabase.query(
                "files",
                arrayOf("id", "name", "size", "mime", "path", "added"),
                null,
                null,
                null,
                null,
                "added DESC"
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(
                        VaultFile(
                            cursor.getString(0),
                            cursor.getString(1),
                            cursor.getLong(2),
                            cursor.getString(3),
                            cursor.getString(4),
                            File(""),
                            cursor.getLong(5)
                        )
                    )
                }
            }
            return list
        }

        fun deleteFile(id: String) {
            writableDatabase.delete("files", "id=?", arrayOf(id))
        }

        fun updateFileSize(id: String, size: Long) {
            val values = ContentValues().apply { put("size", size) }
            writableDatabase.update("files", values, "id=?", arrayOf(id))
        }
    }
}

private fun buildStreamChunkAad(
    chunkPlainSize: Int,
    baseNonce: ByteArray,
    chunkIndex: Long,
    isFinal: Boolean
): ByteArray {
    // 8B magic + 4B chunkPlainSize + 12B baseNonce + 8B chunkIndex + 1B isFinal = 33B AAD
    val aad = ByteArray(33)
    aad[0] = 'A'.code.toByte()
    aad[1] = 'X'.code.toByte()
    aad[2] = 'V'.code.toByte()
    aad[3] = 'L'.code.toByte()
    aad[4] = 'T'.code.toByte()
    aad[5] = '0'.code.toByte()
    aad[6] = '2'.code.toByte()
    aad[7] = 0
    ByteBuffer.wrap(aad, 8, 4).putInt(chunkPlainSize)
    System.arraycopy(baseNonce, 0, aad, 12, 12)
    ByteBuffer.wrap(aad, 24, 8).putLong(chunkIndex)
    aad[32] = if (isFinal) 1 else 0
    return aad
}

private fun readFullyFromStream(input: InputStream, dst: ByteArray): Int {
    var total = 0
    while (total < dst.size) {
        val r = input.read(dst, total, dst.size - total)
        if (r == -1) break
        total += r
    }
    return total
}

data class VaultFile(
    val id: String,
    val name: String,
    val size: Long,
    val mimeType: String,
    val originalPath: String?,
    val file: File,
    val added: Long = 0L
)
