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
 * 验证按容量档位懒加载（不阻塞 wrap 阶段）、档位切换重建与释放、
 * 异常降级、以及 [PlayerMediaCache.clear] 同步释放并清理目录。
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
        var capacity = 256
        var createdCount = 0
        val cache =
            PlayerMediaCache(
                cacheDir = File(tempDir, PlayerMediaCache.CACHE_DIR_NAME),
                databaseProvider = databaseProvider,
                capacityMb = { capacity },
                cacheCreator = { _, _, _ ->
                    createdCount++
                    mockk(relaxed = true)
                },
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
            )

        val dataSource = cache.wrap(upstreamFactory).createDataSource()

        assertThat(dataSource).isSameInstanceAs(upstreamDataSource)
    }

    @Test
    fun `reuses active cache when capacity unchanged and rebuilds on change`() {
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
            )

        val factory = cache.wrap(upstreamFactory)
        factory.createDataSource()
        factory.createDataSource()
        assertThat(createdCaches).hasSize(1)

        capacity = 512
        factory.createDataSource()
        assertThat(createdCaches).hasSize(2)
        verify(exactly = 1) { createdCaches[0].release() }

        capacity = 0
        val afterDisable = factory.createDataSource()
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
            )

        val dataSource = cache.wrap(upstreamFactory).createDataSource()

        assertThat(dataSource).isSameInstanceAs(upstreamDataSource)
    }

    @Test
    fun `clear releases cache removes files and allows rebuild on next load`() {
        val cacheDir = File(tempDir, PlayerMediaCache.CACHE_DIR_NAME).apply { mkdirs() }
        val staleFile = File(cacheDir, "0.v3.exo").apply { writeText("cached") }
        val createdCaches = mutableListOf<SimpleCache>()
        val cache =
            PlayerMediaCache(
                cacheDir = cacheDir,
                databaseProvider = databaseProvider,
                capacityMb = { 256 },
                cacheCreator = { _, _, _ ->
                    mockk<SimpleCache>(relaxed = true).also {
                        every { it.cacheSpace } returns 6L
                        createdCaches += it
                    }
                },
            )

        val factory = cache.wrap(upstreamFactory)
        factory.createDataSource()
        assertThat(createdCaches).hasSize(1)

        cache.clear()

        verify(exactly = 1) { createdCaches[0].release() }
        assertThat(staleFile.exists()).isFalse()

        factory.createDataSource()
        assertThat(createdCaches).hasSize(2)
    }
}
