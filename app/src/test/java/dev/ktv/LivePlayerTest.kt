package dev.ktv

import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import dev.ktv.data.Channel
import dev.ktv.player.LivePlayer
import dev.ktv.player.RouteHistory
import dev.ktv.player.Outcome
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LivePlayerTest {
    private val one = "http://127.0.0.1:1/one.m3u8"
    private val two = "http://127.0.0.1:1/two.m3u8"
    private val channel = Channel("新闻", "本地", listOf(one, two))

    private fun withPlayer(test: (LivePlayer, Player) -> Unit) {
        val view = PlayerView(RuntimeEnvironment.getApplication())
        val player = LivePlayer(view) {}
        try {
            test(player, requireNotNull(view.player))
        } finally {
            player.release()
        }
        assertNull(view.player)
    }

    @Test fun unsupportedManifestCannotCrashAutoplay() = withPlayer { player, engine ->
        val missingModule = "http://127.0.0.1:1/stream.ism/Manifest"
        player.tune(channel.copy(routes = listOf(missingModule, two)), immediate = true)
        assertEquals(1, player.index)
        assertEquals(two, engine.currentMediaItem?.localConfiguration?.uri.toString())
        player.tune(channel.copy(routes = listOf(missingModule)), immediate = true)
        assertTrue(player.failed)
    }

    @Test fun expiredWindowGetsOneFreshStartBeforeFallback() = withPlayer { player, _ ->
        player.tune(channel, immediate = true)
        player.onRenderedFirstFrame()
        val expired = PlaybackException("expired", null, PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW)
        player.onPlayerError(expired)
        assertEquals(0, player.index)
        assertFalse(player.hasFrame)
        player.onPlayerError(expired)
        assertEquals(1, player.index)
        player.onPlayerError(expired)
        assertTrue(player.failed)
    }

    @Test fun pausedRefreshErrorCannotStartAnotherRoute() = withPlayer { player, engine ->
        player.tune(channel, immediate = true)
        player.onRenderedFirstFrame()
        player.toggle()
        player.onPlayerError(PlaybackException("offline", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertFalse(engine.playWhenReady)
        assertEquals(0, player.index)
        player.toggle()
        assertTrue(engine.playWhenReady)
        assertEquals(0, player.index)
    }

    @Test fun replacingPausedChannelUrlsWaitsForExplicitResume() = withPlayer { player, engine ->
        player.tune(channel, immediate = true)
        player.onRenderedFirstFrame()
        player.toggle()
        player.tune(channel.copy(routes = listOf(two)), immediate = true)
        assertFalse(engine.playWhenReady)
        assertTrue(player.paused)
        player.toggle()
        assertTrue(engine.playWhenReady)
        assertEquals(two, engine.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test fun emptyStreamTriesBackupAndRemembersItAcrossReordering() = withPlayer { player, engine ->
        player.tune(channel, immediate = true)
        player.onPlaybackStateChanged(Player.STATE_ENDED)
        assertEquals(1, player.index)
        player.onRenderedFirstFrame()
        player.tune(LivePlayer.sample, immediate = true)
        player.tune(channel.copy(routes = listOf("http://127.0.0.1:1/new.m3u8", one, two)), immediate = true)
        assertEquals(2, player.index)
        assertEquals(two, engine.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test fun decoderFailureStopsUntilExplicitRetryEvenAfterRefreshAndRecreation() {
        val replacement = channel.copy(routes = listOf(two))
        withPlayer { player, engine ->
            player.tune(channel, immediate = true)
            player.onRenderedFirstFrame()
            player.onPlayerError(PlaybackException("codec", null, PlaybackException.ERROR_CODE_DECODING_FAILED))
            assertTrue(player.failed)
            assertFalse(engine.playWhenReady)
            assertNull(engine.currentMediaItem)
            player.tune(replacement, immediate = true)
            player.onRenderedFirstFrame()
            assertFalse(player.hasFrame)
            assertTrue(player.failed)
            assertNull(engine.currentMediaItem)
        }
        withPlayer { player, engine ->
            player.tune(replacement, immediate = true)
            assertTrue(player.failed)
            assertNull(engine.currentMediaItem)
            player.toggle()
            assertEquals(two, engine.currentMediaItem?.localConfiguration?.uri.toString())
            player.onRenderedFirstFrame()
        }
        withPlayer { player, engine ->
            player.tune(channel, immediate = true)
            assertTrue(engine.playWhenReady)
        }
    }

    @Test fun audioOutputFailureDoesNotStartBackup() = withPlayer { player, engine ->
        player.tune(channel, immediate = true)
        player.onPlayerError(PlaybackException("audio", null, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED))
        assertTrue(player.failed)
        assertNull(engine.currentMediaItem)
    }

    @Test fun networkErrorsStillTryAnotherRoute() = withPlayer { player, engine ->
        player.tune(channel, immediate = true)
        player.onPlayerError(PlaybackException("network", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        assertEquals(two, engine.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test fun resumedPausedChannelDoesNotLoadOrStartAudioUntilOk() = withPlayer { player, engine ->
        player.tune(channel, immediate = true, startPaused = true)
        player.tune(channel.copy(routes = listOf(two)), immediate = true)
        assertTrue(player.paused)
        assertFalse(engine.playWhenReady)
        assertNull(engine.currentMediaItem)
        player.toggle()
        assertTrue(engine.playWhenReady)
    }

    @Test fun automaticAttemptsAreBoundedAndManualChoiceStillWorks() = withPlayer { player, engine ->
        val many = channel.copy(routes = List(20) { "http://127.0.0.1:1/$it.ism/Manifest" } + two)
        player.tune(many, immediate = true)
        assertTrue(player.failed)
        assertEquals(7, player.index)
        player.tune(many, immediate = true, manual = 20)
        assertEquals(two, engine.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test fun uiSizeCannotCapVideoOrOverrideRendererLimits() = withPlayer { player, engine ->
        val parameters = engine.trackSelectionParameters as androidx.media3.exoplayer.trackselection.DefaultTrackSelector.Parameters
        assertEquals(Int.MAX_VALUE, parameters.viewportWidth)
        assertEquals(Int.MAX_VALUE, parameters.viewportHeight)
        assertEquals(Int.MAX_VALUE, parameters.maxVideoWidth)
        assertEquals(Int.MAX_VALUE, parameters.maxVideoHeight)
        assertFalse(parameters.exceedRendererCapabilitiesIfNecessary)
        assertFalse(parameters.forceHighestSupportedBitrate)
        RouteHistory(RuntimeEnvironment.getApplication()).highBitrate = true
        player.applyQuality()
        assertTrue(engine.trackSelectionParameters.forceHighestSupportedBitrate)
        assertEquals(Int.MAX_VALUE, engine.trackSelectionParameters.viewportHeight)
    }

    @Test fun scrollingAndRepeatedFrameEventsDoNotFalsifyHistory() = withPlayer { player, _ ->
        val app = RuntimeEnvironment.getApplication()
        player.tune(channel)
        player.tune(LivePlayer.sample, immediate = true)
        assertNull(RouteHistory(app).lookup(one))
        player.tune(channel, immediate = true)
        player.onRenderedFirstFrame()
        val frame = RouteHistory(app).lookup(one)
        assertEquals(Outcome.FRAME, frame?.outcome)
        player.onRenderedFirstFrame()
        assertEquals(frame, RouteHistory(app).lookup(one))
        player.onPlaybackStateChanged(Player.STATE_BUFFERING)
        player.onPlaybackStateChanged(Player.STATE_READY)
        player.onRenderedFirstFrame()
        assertEquals(0, RouteHistory(app).lookup(one)?.stalls)
        player.onPlayerError(PlaybackException("network", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertEquals(Outcome.INPUT, RouteHistory(app).lookup(one)?.outcome)
        assertNull(RouteHistory(app).lookup(two))
    }

    @Test fun recentWatcherOnlyReceivesFirstFramesFromRealChannels() {
        val seen = mutableListOf<Channel>()
        val view = PlayerView(RuntimeEnvironment.getApplication())
        val player = LivePlayer(view, watched = { seen.add(it) }) {}
        try {
            player.tune(channel)
            player.tune(LivePlayer.sample, immediate = true)
            player.onRenderedFirstFrame()
            player.tune(channel, immediate = true)
            player.onPlayerError(PlaybackException("offline", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
            assertTrue(seen.isEmpty())
            player.onRenderedFirstFrame()
            player.onRenderedFirstFrame()
            assertEquals(listOf(channel), seen)
        } finally {
            player.release()
        }
    }

    @Test fun conservativeModeStopsAfterFirstErrorWithoutChangingResolutionCap() {
        val history = RouteHistory(RuntimeEnvironment.getApplication())
        history.highBitrate = true
        history.compatible = true
        withPlayer { player, engine ->
            player.tune(channel, immediate = true)
            assertFalse(engine.trackSelectionParameters.forceHighestSupportedBitrate)
            assertEquals(Int.MAX_VALUE, engine.trackSelectionParameters.maxVideoHeight)
            player.onPlayerError(PlaybackException("io", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
            assertTrue(player.failed)
            assertEquals(0, player.index)
            player.tune(channel, immediate = true, manual = 1)
            assertEquals(two, engine.currentMediaItem?.localConfiguration?.uri.toString())
        }
    }

    @Test fun atMostThreeActualOpensAndNoAutomaticRetryOfIsolatedAddress() = withPlayer { player, engine ->
        val list = channel.copy(routes = List(6) { "http://127.0.0.1:1/test$it.m3u8" })
        player.tune(list, immediate = true)
        repeat(3) { player.onPlayerError(PlaybackException("network", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)) }
        assertTrue(player.failed)
        assertEquals(2, player.index)
        player.tune(channel, true)
        player.onPlayerError(PlaybackException("video", null, PlaybackException.ERROR_CODE_DECODING_FAILED))
        val alias = channel.copy(name = "另一个频道")
        player.tune(alias, true)
        assertEquals(two, engine.currentMediaItem?.localConfiguration?.uri.toString())
        player.onPlayerError(PlaybackException("network", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertTrue(player.failed)
        assertEquals(1, player.index)
        player.tune(alias, true, 0)
        player.onRenderedFirstFrame()
        assertFalse(RouteHistory(RuntimeEnvironment.getApplication()).isolated(one))
    }
}
