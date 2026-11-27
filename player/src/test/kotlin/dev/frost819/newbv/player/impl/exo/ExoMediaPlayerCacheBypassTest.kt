package dev.frost819.newbv.player.impl.exo

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * [ExoMediaPlayer] 媒体缓存旁路路由的单元测试。
 *
 * 直接验证 HLS（`.m3u8`）识别与数据源工厂路由规则：即使点播会话启用了缓存，
 * HLS 流也必须绕过缓存；关闭缓存的会话（直播）任何协议都必须直连上游。
 */
@OptIn(UnstableApi::class)
class ExoMediaPlayerCacheBypassTest {
    private val upstream: DataSource.Factory = mockk()
    private val cached: DataSource.Factory = mockk()

    @Test
    fun `isHlsUrl recognizes m3u8 urls regardless of query fragment or case`() {
        assertThat(ExoMediaPlayer.isHlsUrl("https://cdn.example/live/master.m3u8")).isTrue()
        assertThat(ExoMediaPlayer.isHlsUrl("  https://cdn.example/live/master.M3U8?token=abc#frag  ")).isTrue()
        assertThat(ExoMediaPlayer.isHlsUrl("https://cdn.example/vod/video.m4s?deadline=123")).isFalse()
        assertThat(ExoMediaPlayer.isHlsUrl("https://cdn.example/live/stream.flv?expires=999")).isFalse()
    }

    @Test
    fun `hls bypasses media cache even when enableMediaCache is true`() {
        val selected =
            ExoMediaPlayer.selectDataSourceFactory(
                isHls = true,
                enableMediaCache = true,
                upstream = upstream,
                cached = cached,
            )

        assertThat(selected).isSameInstanceAs(upstream)
    }

    @Test
    fun `disabled session bypasses media cache for non-hls streams`() {
        val selected =
            ExoMediaPlayer.selectDataSourceFactory(
                isHls = false,
                enableMediaCache = false,
                upstream = upstream,
                cached = cached,
            )

        assertThat(selected).isSameInstanceAs(upstream)
    }

    @Test
    fun `vod non-hls uses cached data source factory when enabled`() {
        val selected =
            ExoMediaPlayer.selectDataSourceFactory(
                isHls = false,
                enableMediaCache = true,
                upstream = upstream,
                cached = cached,
            )

        assertThat(selected).isSameInstanceAs(cached)
    }
}
