@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package dev.materialffmpeg.app

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.VideoCodec
import dev.materialffmpeg.preset.VideoSettings
import dev.materialffmpeg.preset.VideoStream

/** Who does a step of the work */
enum class Worker { HW, GPU, CPU, SW }

/** The way of the video, such as "h264 HW → GPU → hevc HW". Between two HW codecs, CPU means that the frames pass through memory */
data class Pipeline(val steps: List<Step>) {
    /** [codec] is null for what happens between the codecs */
    data class Step(val codec: String?, val worker: Worker) {
        override fun toString() = listOfNotNull(codec, worker.name).joinToString(" ")
    }

    val usesHardware get() = steps.any { it.worker == Worker.HW }

    override fun toString() = steps.joinToString(" → ")

    companion object {
        /** What the command is made for. Null when no video is encoded */
        fun planned(decoding: CommandBuilder.Decoding, video: VideoSettings, source: VideoStream): Pipeline? {
            val hardware = decoding != CommandBuilder.Decoding.SOFTWARE
            return when (video) {
                is VideoSettings.Encode -> of(source.codec, hardware, if (video.encoder.hardware) video.encoder.codec.ffName else video.encoder.ffName, video.encoder.hardware,
                    gpu = decoding == CommandBuilder.Decoding.GPU, onSurface = decoding.onSurface)
                is VideoSettings.Custom -> of(source.codec, hardware, video.encoder, false)
                else -> null
            }
        }

        /**
         * What FFmpeg really uses, from the line it logs for each output stream:
         * `Stream #0:0 -> #0:0 (h264 (h264_mediacodec) -> hevc (hevc_mediacodec))`. Null for other lines, and for streams
         * that are copied or have nothing to do with the codecs there is hardware for, such as audio.
         */
        fun actual(line: String, args: List<String>, hasHardware: (codec: VideoCodec, encoder: Boolean) -> Boolean): Pipeline? {
            val (from, decoder, to, encoder) = MAPPING.find(line)?.destructured ?: return null
            if (VideoCodec.entries.none { it.ffName == from || it.ffName == to }) return null
            fun hardware(codec: String, name: String, encodes: Boolean) =
                name.endsWith("_mediacodec") && VideoCodec.entries.any { it.ffName == codec && hasHardware(it, encodes) }
            val encodes = hardware(to, encoder, true)
            return of(from, hardware(from, decoder, false), if (encodes) to else if (encoder == "native") to else encoder, encodes,
                gpu = args.any { "scale_mediacodec" in it }, onSurface = args.windowed(2).any { it == listOf("-hwaccel_output_format", "mediacodec") })
        }

        private fun of(from: String, decodes: Boolean, to: String, encodes: Boolean, gpu: Boolean = false, onSurface: Boolean = false) = Pipeline(listOfNotNull(
            Step(from, if (decodes) Worker.HW else Worker.SW),
            if (!decodes || !encodes) null else if (gpu) Step(null, Worker.GPU) else if (!onSurface) Step(null, Worker.CPU) else null,
            Step(to, if (encodes) Worker.HW else Worker.SW),
        ))

        private val MAPPING = Regex("""Stream #\S+ -> #\S+ \((\w+) \((\S+)\) -> (\w+) \((\S+)\)\)""")
    }
}

/** The steps as badges, on more than one line where the screen is narrow */
@Composable
fun PipelineBadges(pipeline: Pipeline, modifier: Modifier = Modifier) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        pipeline.steps.forEachIndexed { i, step ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (i > 0) Text("→", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                WorkerBadge(step.worker, step.toString())
            }
        }
    }
}

/** Green for codec hardware, blue for the GPU, orange for the CPU. The icon tells them apart without the color */
@Composable
fun WorkerBadge(worker: Worker, text: String = worker.name) {
    val dark = isSystemInDarkTheme()
    val (container, content) = when (worker) {
        Worker.HW -> if (dark) Color(0xFF17602F) to Color(0xFFC6F7D0) else Color(0xFFBFF0CA) to Color(0xFF07471D)
        Worker.GPU -> if (dark) Color(0xFF1D4A8F) to Color(0xFFD8E4FF) else Color(0xFFD0E0FF) to Color(0xFF0A3478)
        Worker.CPU, Worker.SW -> if (dark) Color(0xFF6B3D0C) to Color(0xFFFFDDBA) else Color(0xFFFFDFBF) to Color(0xFF6B3500)
    }
    val icon = when (worker) {
        Worker.HW -> BoltIcon
        Worker.GPU -> LayersIcon
        Worker.CPU, Worker.SW -> CodeIcon
    }
    Row(
        Modifier.background(container, CircleShape).padding(start = 8.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(icon, contentDescription = null, Modifier.size(16.dp), tint = content)
        Text(text, style = MaterialTheme.typography.labelLarge, color = content, maxLines = 1)
    }
}

private fun icon(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
    .addPath(PathParser().parsePathString(path).toNodes(), fill = SolidColor(Color.Black)).build()

/** Material Symbols "memory" (Apache 2.0) */
val ChipIcon = icon("Chip", "M15,9H9v6h6V9zM13,13h-2v-2h2V13zM21,11V9h-2V7c0,-1.1 -0.9,-2 -2,-2h-2V3h-2v2h-2V3H9v2H7C5.9,5 5,5.9 5,7v2H3v2h2v2H3v2h2v2c0,1.1 0.9,2 2,2h2v2h2v-2h2v2h2v-2h2c1.1,0 2,-0.9 2,-2v-2h2v-2h-2v-2H21zM17,17H7V7h10V17z")
val BoltIcon = icon("Bolt", "M13,2L5,14H11L10,22L19,9H13Z")
private val LayersIcon = icon("Layers", "M12,2L22,9L12,16L2,9ZM4,13.4L12,19L20,13.4L22,14.8L12,21.8L2,14.8Z")
val CodeIcon = icon("Code", "M9.4,16.6L4.8,12L9.4,7.4L8,6L2,12L8,18ZM14.6,16.6L19.2,12L14.6,7.4L16,6L22,12L16,18Z")

/** What the hardware of this device does, as far as this app uses it */
@Composable
fun HardwareSheet(vm: MainViewModel, onDismiss: () -> Unit) {
    val results by vm.hwResults.collectAsStateWithLifecycle()
    val testing by vm.hwTesting.collectAsStateWithLifecycle()
    val support = remember(results) { vm.hwSupport() }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            Text(stringResource(R.string.hardware), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.headlineSmallEmphasized)
            if (testing) Text(stringResource(R.string.hw_testing), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp)) {
                Spacer(Modifier.weight(1f))
                listOf(R.string.decode, R.string.encode).forEach { Text(stringResource(it), Modifier.width(CELL), style = MaterialTheme.typography.labelLarge) }
            }
            val rows: List<Pair<String, @Composable () -> Unit>> = support.codecs.map { c ->
                c.label to @Composable { Cell(c.decodes, c.decodesTenBit); Cell(c.encodes, c.encodesTenBit) }
            } + listOf(
                stringResource(R.string.group_audio) to @Composable { Cell(false); Cell(false) },
                stringResource(R.string.scaling) to @Composable { Cell(if (support.scales) Worker.GPU else Worker.CPU, width = CELL * 2) },
                "HDR → SDR" to @Composable { Cell(if (support.toneMaps) Worker.GPU else Worker.CPU, width = CELL * 2) },
            )
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                rows.forEachIndexed { i, (label, cells) ->
                    SegmentedListItem(shapes = ListItemDefaults.segmentedShapes(i, rows.size), trailingContent = { Row { cells() } }) { Text(label) }
                }
            }
        }
    }
}

private val CELL = 104.dp

@Composable
private fun Cell(hardware: Boolean, tenBit: Boolean = false) = Cell(if (hardware) Worker.HW else Worker.SW, if (hardware && tenBit) "HW 10bit" else null)

@Composable
private fun Cell(worker: Worker, text: String? = null, width: Dp = CELL) = Box(Modifier.width(width)) { WorkerBadge(worker, text ?: worker.name) }

class HwSupport(val codecs: List<Codec>, val scales: Boolean, val toneMaps: Boolean) {
    class Codec(val label: String, val decodes: Boolean, val decodesTenBit: Boolean, val encodes: Boolean, val encodesTenBit: Boolean)
}
