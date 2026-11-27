package dev.frost819.newbv.app.util

import android.content.Context
import dev.frost819.newbv.data.datastore.Prefs
import dev.frost819.newbv.player.cache.PlayerMediaCache
import java.io.File

/**
 * 缓存管理器（缓存满阈值自动清理）。
 *
 * 统一管理应用缓存（图片缓存 + 更新包下载 + 播放媒体缓存等目录）：
 * - 大小统计：递归计算 [cacheDirs] 与 [mediaCacheDir] 的总字节数。
 * - 阈值检查：App 启动 + 缓存写入后调用 [checkCache]，只针对 [cacheDirs] 执行
 *   按阈值（[thresholdMb]）的 LRU 清理，不介入 [mediaCacheDir]。
 * - 播放媒体缓存另有独立的容量档位（`Prefs.playbackCacheMb`）与 Media3 `SimpleCache`
 *   内置 LRU 淘汰机制，互不架空；手动全清（[clearAll]）时优先通过 [clearMediaCache]
 *   同步释放 `SimpleCache` 后清盘，避免底层删文件造成索引与内存状态分裂。
 * - 受 [Prefs.cacheAutoClean] 开关控制，关闭后不自动清理。
 *
 * 本类无自身状态（状态都在磁盘与 Prefs 中），可按需创建实例；
 * 构造参数全部可注入，便于纯 JVM 单元测试。
 *
 * @param cacheDirs 受通用阈值管理与 LRU 自动淘汰的缓存目录列表（图片/更新包等）。
 * @param thresholdMb 缓存阈值（MB）提供者，0 表示不限制；每次检查时读取最新值。
 * @param autoCleanEnabled 自动清空开关提供者，每次检查时读取最新值。
 * @param mediaCacheDir 播放媒体缓存目录，仅计入总大小展示与手动 [clearAll]（无独立回调时兜底删除）。
 * @param clearMediaCache 释放并清空 `SimpleCache` 的回调（优先使用，避免直接删目录导致索引失步）。
 */
class CacheManager(
    private val cacheDirs: List<File>,
    private val thresholdMb: () -> Int = { Prefs.cacheThreshold },
    private val autoCleanEnabled: () -> Boolean = { Prefs.cacheAutoClean },
    private val mediaCacheDir: File? = null,
    private val clearMediaCache: (() -> Unit)? = null,
) {
    /**
     * 从 Android [Context] 构建缓存管理器。
     *
     * @param context 任意 Context（自动取 applicationContext.cacheDir 下的缓存目录）。
     * @param clearMediaCache 可选的媒体缓存清理回调（建议传入 `PlayerMediaCache::clear`）。
     */
    constructor(
        context: Context,
        clearMediaCache: (() -> Unit)? = null,
    ) : this(
        cacheDirs =
            listOf(
                File(context.cacheDir, IMAGE_CACHE_DIR),
                File(context.cacheDir, OTHER_CACHE_DIR),
            ),
        mediaCacheDir = File(context.cacheDir, PlayerMediaCache.CACHE_DIR_NAME),
        clearMediaCache = clearMediaCache,
    )

    /** 当前缓存总大小（字节，含图片/更新缓存及播放媒体缓存）。 */
    fun cacheSize(): Long {
        val baseSize = cacheDirs.sumOf { folderSize(it) }
        val mediaSize = mediaCacheDir?.let { folderSize(it) } ?: 0L
        return baseSize + mediaSize
    }

    /**
     * 手动清空全部缓存（删除通用缓存目录内容，并通过 [clearMediaCache] 释放并清空媒体缓存）。
     */
    fun clearAll() {
        cacheDirs.forEach { dir ->
            dir.listFiles()?.forEach { it.deleteRecursively() }
        }
        if (clearMediaCache != null) {
            clearMediaCache.invoke()
        } else {
            mediaCacheDir?.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    /**
     * 检查缓存：开启自动清理且总大小超过阈值时，清理至阈值的
     * [CLEAN_TARGET_RATIO] 比例。
     *
     * @param preserve 需要保留的文件（如刚下载完待安装的 APK），清理时跳过。
     * @return 本次清理删除的字节数，未触发清理返回 0。
     */
    fun checkCache(preserve: File? = null): Long {
        if (!autoCleanEnabled()) return 0L
        val thresholdBytes = thresholdMb().toBytes()
        if (thresholdBytes <= 0L) return 0L // 不限制
        // 仅依据通用缓存（cacheDirs）自身大小判定超限：播放媒体缓存另有独立容量与淘汰器，
        // 避免媒体缓存高于通用阈值时把图片/更新缓存误清空到 0 字节
        val managedSize = cacheDirs.sumOf { folderSize(it) }
        if (managedSize <= thresholdBytes) return 0L
        return evictLru(
            cacheDirs,
            (thresholdBytes * CLEAN_TARGET_RATIO).toLong(),
            preserve,
        )
    }

    /**
     * LRU 清理核心：跨 [dirs] 删除最旧的文件，直到总大小不超过 [targetBytes]。
     *
     * 全部目录的文件合并后按 lastModified 升序删除（最旧优先），只删除文件
     * 不删除目录本身；[preserve] 指定的文件参与大小统计但不会被删除。
     *
     * @param dirs 目标目录列表，不存在的目录自动忽略。
     * @param targetBytes 目标总大小（字节）。
     * @param preserve 需要保留的文件，可为 null。
     * @return 实际删除的字节数。
     */
    internal fun evictLru(
        dirs: List<File>,
        targetBytes: Long,
        preserve: File? = null,
    ): Long {
        val files =
            dirs
                .filter { it.exists() }
                .flatMap { dir -> dir.walkTopDown().filter { it.isFile }.toList() }
        var total = files.sumOf { it.length() }
        if (total <= targetBytes) return 0L

        var freed = 0L
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= targetBytes) break
            if (file == preserve) continue
            val length = file.length()
            if (file.delete()) {
                total -= length
                freed += length
            }
        }
        return freed
    }

    companion object {
        /** 图片缓存目录名（与 Coil 磁盘缓存目录一致）。 */
        const val IMAGE_CACHE_DIR = "image_cache"

        /** 其他缓存目录名（更新包下载等）。 */
        const val OTHER_CACHE_DIR = "update_downloader"

        /** 字节/MB 换算基数。 */
        const val BYTES_PER_MB: Long = 1024L * 1024L

        /** 阈值"不限制"标识（0）。 */
        const val THRESHOLD_UNLIMITED = 0

        /** 清理目标比例：清理至阈值的 80%，避免刚清理又立即触发。 */
        internal const val CLEAN_TARGET_RATIO = 0.8

        /** 自动清理关闭时 Coil 磁盘缓存的 maxSizeBytes（1TB，实际等同不限制）。 */
        const val UNLIMITED_DISK_CACHE_BYTES: Long = 1L shl 40

        /**
         * 递归统计目录内所有文件的总大小（字节）。
         *
         * @param dir 目标目录，不存在时返回 0。
         */
        fun folderSize(dir: File): Long {
            if (!dir.exists()) return 0L
            return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }

        private fun Int.toBytes(): Long = this * BYTES_PER_MB
    }
}
