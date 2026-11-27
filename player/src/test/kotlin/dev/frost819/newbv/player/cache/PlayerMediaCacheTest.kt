package dev.frost819.newbv.player.cache

import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.SimpleCache
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * [PlayerMediaCache] 生命周期与惰性加载单元测试。
 *
 * 验证会话级档位锁定（不阻塞 wrap、播放中途改设置不释放活跃 cache、下个会话生效）、
 * 异常降级、以及 [PlayerMediaCache.clear] 同步释放并清理索引与磁盘目录。
 */
@OptIn(UnstableApi::class)
class PlayerMediaCacheTest {
    @TempDir
    lateinit var tempDir: File

    private val databaseProvider: DatabaseProvider = mockk(relaxed = true)
    private val upstreamDataSource: DataSource = mockk(relaxed = true)
    private val upstreamFactory: DataSource.Factory = DataSource.Factory { upstreamDataSource }

    @Test
    fun `wrap is lazy and skips cache creation until createDataSource is called`() {
        var createdCount = 0
        val cache =
            PlayerMediaCache(
                cacheDir = File(tempDir, PlayerMediaCache.CACHE_DIR_NAME),
                databaseProvider = databaseProvider,
                capacityMb = { 256 },
                cacheCreator = { _, _, _ ->
                    createdCount++
                    mockk(relaxed = true)
                },
                cacheDeleter = { _, _ -> },
            )

        val wrapped = cache.wrap(upstreamFactory)

        assertThat(createdCount).isEqualTo(0)

        val dataSource = wrapped.createDataSource()

        assertThat(createdCount).isEqualTo(1)
        assertThat(dataSource).isInstanceOf(CacheDataSource::class.java)
    }

    @Test
    fun `wrap delegates to upstream without creating cache when capacity is zero`() {
        val cache =
            PlayerMediaCache(
                cacheDir = File(tempDir, PlayerMediaCache.CACHE_DIR_NAME),
                databaseProvider = databaseProvider,
                capacityMb = { 0 },
                cacheCreator = { _, _, _ -> error("must not create cache when disabled") },
                cacheDeleter = { _, _ -> },
            )

        val dataSource = cache.wrap(upstreamFactory).createDataSource()

        assertThat(dataSource).isSameInstanceAs(upstreamDataSource)
    }

    @Test
    fun `locks capacity per session and applies updates only on next playback session`() {
        var capacity = 256
        val createdCaches = mutableListOf<SimpleCache>()
        val cache =
            PlayerMediaCache(
                cacheDir = File(tempDir, PlayerMediaCache.CACHE_DIR_NAME),
                databaseProvider = databaseProvider,
                capacityMb = { capacity },
                cacheCreator = { _, _, _ ->
                    mockk<SimpleCache>(relaxed = true).also { createdCaches += it }
                },
                cacheDeleter = { _, _ -> },
            )

        // 第一播放会话锁定为 256MB；中途切换全局档位不得释放或重建当前活跃 cache
        val session1 = cache.wrap(upstreamFactory)
        capacity = 512
        session1.createDataSource()
        session1.createDataSource()
        assertThat(createdCaches).hasSize(1)
        verify(exactly = 0) { createdCaches[0].release() }

        // 下一个播放会话才读取 512MB 并替换旧实例
        val session2 = cache.wrap(upstreamFactory)
        session2.createDataSource()
        assertThat(createdCaches).hasSize(2)
        verify(exactly = 1) { createdCaches[0].release() }

        // 设为关闭（0），再下个会话释放旧实例并直连上游
        capacity = 0
        val session3 = cache.wrap(upstreamFactory)
        val afterDisable = session3.createDataSource()
        assertThat(afterDisable).isSameInstanceAs(upstreamDataSource)
        verify(exactly = 1) { createdCaches[1].release() }
    }

    @Test
    fun `falls back to upstream when cache initialization fails`() {
        val cache =
            PlayerMediaCache(
                cacheDir = File(tempDir, PlayerMediaCache.CACHE_DIR_NAME),
                databaseProvider = databaseProvider,
                capacityMb = { 256 },
                cacheCreator = { _, _, _ -> error("disk readonly") },
                cacheDeleter = { _, _ -> },
            )

        val dataSource = cache.wrap(upstreamFactory).createDataSource()

        assertThat(dataSource).isSameInstanceAs(upstreamDataSource)
    }

    @Test
    fun `clear releases cache invokes deleter after release removes files and allows rebuild`() {
        val cacheDir = File(tempDir, PlayerMediaCache.CACHE_DIR_NAME).apply { mkdirs() }
        val staleFile = File(cacheDir, "0.v3.exo").apply { writeText("cached") }
        val createdCaches = mutableListOf<SimpleCache>()
        val events = mutableListOf<String>()
        val cache =
            PlayerMediaCache(
                cacheDir = cacheDir,
                databaseProvider = databaseProvider,
                capacityMb = { 256 },
                cacheCreator = { _, _, _ ->
                    mockk<SimpleCache>(relaxed = true).also {
                        every { it.cacheSpace } returns 6L
                        every { it.release() } answers { events += "release" }
                        createdCaches += it
                    }
                },
                cacheDeleter = { dir, db ->
                    assertThat(dir).isEqualTo(cacheDir)
                    assertThat(db).isSameInstanceAs(databaseProvider)
                    events += "delete"
                },
            )

        val session1 = cache.wrap(upstreamFactory)
        session1.createDataSource()
        assertThat(createdCaches).hasSize(1)

        cache.clear()

        assertThat(events).containsExactly("release", "delete").inOrder()
        assertThat(staleFile.exists()).isFalse()

        val session2 = cache.wrap(upstreamFactory)
        session2.createDataSource()
        assertThat(createdCaches).hasSize(2)
    }
}
