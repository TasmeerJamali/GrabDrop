package app.grabdrop.ui.screens

import android.content.res.AssetManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.grabdrop.ui.AppViewModel
import app.grabdrop.ui.components.Glyphs
import app.grabdrop.ui.theme.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One piece of the licenses screen: a heading, or a short run of license text. */
sealed class LicenseBlock {
    abstract val id: Int

    data class Heading(override val id: Int, val text: String, val major: Boolean) : LicenseBlock()

    data class Body(override val id: Int, val text: String, val mono: Boolean) : LicenseBlock()
}

/**
 * Turns the bundled notice files into blocks small enough for a lazy list: MediaPipe's notice
 * alone is over 3 MB of text, one section per component, separated by lines of "=".
 */
object LicenseText {
    private const val MAX_BLOCK_CHARS = 3_000

    fun parse(notices: String, apache: String, mediapipe: String): List<LicenseBlock> {
        val out = ArrayList<LicenseBlock>()
        var id = 0
        fun body(text: String, mono: Boolean) {
            for (chunk in chunks(text)) out.add(LicenseBlock.Body(id++, chunk, mono))
        }
        // The summary: a line in capitals on its own is a heading, every other paragraph is text.
        for (paragraph in paragraphs(notices)) {
            if (isHeading(paragraph)) out.add(LicenseBlock.Heading(id++, paragraph, major = false)) else body(paragraph, mono = false)
        }
        out.add(LicenseBlock.Heading(id++, "Apache License 2.0", major = true))
        body(apache, mono = true)
        out.add(LicenseBlock.Heading(id++, "MediaPipe notices", major = true))
        for (section in mediapipe.split(Regex("""(?m)^={5,}[ \t]*\r?$"""))) {
            val lines = section.lines().dropWhile { it.isBlank() }
            if (lines.isEmpty()) continue
            val rest = lines.drop(1).joinToString("\n").trimEnd()
            if (rest.isBlank()) {
                body(lines.first(), mono = true)
                continue
            }
            out.add(LicenseBlock.Heading(id++, lines.first().trim(), major = false))
            body(rest, mono = true)
        }
        return out
    }

    /** Paragraphs separated by blank lines, each one's lines joined, so wrapped text reflows on any screen. */
    internal fun paragraphs(text: String): List<String> {
        val result = ArrayList<String>()
        val current = ArrayList<String>()
        for (line in text.lines()) {
            if (line.isBlank()) {
                if (current.isNotEmpty()) result.add(current.joinToString(" "))
                current.clear()
            } else {
                current.add(line.trim())
            }
        }
        if (current.isNotEmpty()) result.add(current.joinToString(" "))
        return result
    }

    private fun isHeading(paragraph: String): Boolean =
        paragraph.length <= 60 && paragraph.any { it.isLetter() } && paragraph == paragraph.uppercase()

    /** Splits at blank lines into pieces of at most about [MAX_BLOCK_CHARS]; a huge paragraph is cut at line ends. */
    internal fun chunks(text: String): List<String> {
        val result = ArrayList<String>()
        val current = StringBuilder()
        fun flush() {
            val s = current.toString().trim('\n', '\r')
            if (s.isNotBlank()) result.add(s)
            current.setLength(0)
        }
        for (paragraph in text.replace("\r\n", "\n").split(Regex("\n{2,}"))) {
            if (current.isNotEmpty() && current.length + paragraph.length > MAX_BLOCK_CHARS) flush()
            if (paragraph.length > MAX_BLOCK_CHARS) {
                for (line in paragraph.lines()) {
                    if (current.length + line.length > MAX_BLOCK_CHARS) flush()
                    current.append(line).append('\n')
                }
                flush()
            } else {
                if (current.isNotEmpty()) current.append("\n\n")
                current.append(paragraph)
            }
        }
        flush()
        return result
    }

    fun load(assets: AssetManager): List<LicenseBlock> {
        fun read(name: String) = assets.open("licenses/$name").use { it.readBytes().toString(Charsets.UTF_8) }
        return parse(read("NOTICES.txt"), read("LICENSE-APACHE-2.0.txt"), read("mediapipe-NOTICE.txt"))
    }
}

@Composable
fun LicensesScreen(vm: AppViewModel) {
    val context = LocalContext.current
    val blocks by produceState<List<LicenseBlock>?>(null) {
        value = withContext(Dispatchers.IO) { LicenseText.load(context.assets) }
    }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { vm.back() }) { Icon(Glyphs.Back, contentDescription = "Back", tint = Palette.Text) }
            Text("Open-source licenses", style = MaterialTheme.typography.titleLarge)
        }
        val list = blocks
        if (list == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Palette.Accent) }
        } else {
            LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
                items(list, key = { it.id }) { block ->
                    when (block) {
                        is LicenseBlock.Heading -> Text(
                            block.text,
                            style = if (block.major) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge,
                            color = if (block.major) Palette.Text else Palette.Accent,
                            modifier = Modifier.padding(top = if (block.major) 28.dp else 18.dp, bottom = 6.dp),
                        )
                        is LicenseBlock.Body -> Text(
                            block.text,
                            style = if (block.mono) MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp)
                            else MaterialTheme.typography.bodyMedium,
                            color = if (block.mono) Palette.TextDim else Palette.Text,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                }
            }
        }
    }
}
