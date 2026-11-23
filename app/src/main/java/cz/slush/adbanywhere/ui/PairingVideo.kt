/*
 * PairingVideo - the 20 second walkthrough of the pairing steps, bundled in res/raw.
 *
 * It opens from the pairing card, before Android's dialog exists: the player is an
 * activity of this app, and leaving Settings closes Android's pairing dialog, so
 * the video must not be offered while a code is on screen.
 */
package cz.slush.adbanywhere.ui

import android.net.Uri
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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

@Composable
fun PairingVideoDialog(onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        var ended by remember { mutableStateOf(false) }
        var player by remember { mutableStateOf<VideoView?>(null) }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { context ->
                    VideoView(context).apply {
                        setVideoURI(
                            Uri.parse(
                                "android.resource://${context.packageName}/${R.raw.pairing_walkthrough}",
                            ),
                        )
                        setOnPreparedListener { it.isLooping = false; start() }
                        setOnCompletionListener { ended = true }
                        player = this
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
            ) {
                Surface(color = Color.Black.copy(alpha = 0.5f), shape = androidx.compose.foundation.shape.CircleShape) {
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
                    Surface(color = Color.Black.copy(alpha = 0.55f), shape = androidx.compose.foundation.shape.CircleShape) {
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
            onDispose { player?.stopPlayback() }
        }
    }
}
