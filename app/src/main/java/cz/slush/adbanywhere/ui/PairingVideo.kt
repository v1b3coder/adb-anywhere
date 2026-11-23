/*
 * PairingVideo - the 20 second walkthrough of the pairing steps, bundled in res/raw.
 *
 * It opens from the pairing card, before Android's dialog exists: the player is an
 * activity of this app, and leaving Settings closes Android's pairing dialog, so
 * the video must not be offered while a code is on screen.
 *
 * It plays at 0.8x: the take moves at the speed of a scripted run, and taps and
 * screen changes go by faster than a first-time viewer follows. VideoView owns its
 * MediaPlayer and cannot change the rate, so the player is built here.
 */
package cz.slush.adbanywhere.ui

import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cz.slush.adbanywhere.R

/** 24 frames per second instead of the recording's 30. */
private const val SPEED = 0.8f

/**
 * The surface and the player can go away in either order when the dialog closes,
 * and a stop() on an already released surface throws; both paths come here.
 */
private fun releasePlayer(player: MediaPlayer?) {
    player ?: return
    runCatching { player.stop() }
    runCatching { player.release() }
}

@Composable
fun PairingVideoDialog(onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        var ended by remember { mutableStateOf(false) }
        var player by remember { mutableStateOf<MediaPlayer?>(null) }

        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            AndroidView(
                factory = { context ->
                    TextureView(context).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(
                                texture: SurfaceTexture,
                                width: Int,
                                height: Int,
                            ) {
                                val media = MediaPlayer()
                                media.setDataSource(
                                    context,
                                    Uri.parse(
                                        "android.resource://${context.packageName}/" +
                                            R.raw.pairing_walkthrough,
                                    ),
                                )
                                media.setSurface(Surface(texture))
                                media.setOnPreparedListener {
                                    it.playbackParams = it.playbackParams.setSpeed(SPEED)
                                    it.start()
                                }
                                media.setOnCompletionListener { ended = true }
                                media.prepareAsync()
                                player = media
                            }

                            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                                releasePlayer(player)
                                player = null
                                return true
                            }

                            override fun onSurfaceTextureSizeChanged(
                                texture: SurfaceTexture,
                                width: Int,
                                height: Int,
                            ) = Unit

                            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                        }
                    }
                },
                modifier = Modifier.fillMaxHeight().aspectRatio(720f / 1734f),
            )

            IconButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
            ) {
                Surface(color = Color.Black.copy(alpha = 0.5f), shape = CircleShape) {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "Close the walkthrough",
                        tint = Color.White,
                        modifier = Modifier.padding(10.dp).size(26.dp),
                    )
                }
            }

            if (ended) {
                IconButton(onClick = {
                    ended = false
                    player?.seekTo(0)
                    player?.start()
                }) {
                    Surface(color = Color.Black.copy(alpha = 0.55f), shape = CircleShape) {
                        Icon(
                            Icons.Rounded.Replay,
                            contentDescription = "Play again",
                            tint = Color.White,
                            modifier = Modifier.padding(18.dp).size(40.dp),
                        )
                    }
                }
            }
        }

        DisposableEffect(Unit) {
            onDispose {
                releasePlayer(player)
                player = null
            }
        }
    }
}
