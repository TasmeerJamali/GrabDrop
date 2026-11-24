package app.grabdrop.cli

import app.grabdrop.core.beam.ArrayImage
import app.grabdrop.core.beam.Beam
import app.grabdrop.core.beam.BeamBundle
import app.grabdrop.core.beam.BeamItem
import app.grabdrop.core.beam.BeamKeyLight
import app.grabdrop.core.beam.BeamKeyListener
import app.grabdrop.core.beam.BeamKeys
import app.grabdrop.core.beam.BeamPacer
import app.grabdrop.core.beam.BeamSeal
import app.grabdrop.core.beam.BeamReceiver
import app.grabdrop.core.beam.BeamSender
import app.grabdrop.core.beam.BeamWatch
import app.grabdrop.core.beam.Chime
import app.grabdrop.core.beam.LightDecoder
import app.grabdrop.core.beam.LightEncoder
import app.grabdrop.core.beam.LightGrid
import app.grabdrop.core.files.MimeTypes
import app.grabdrop.core.json.Json
import app.grabdrop.core.protocol.ItemMeta
import app.grabdrop.core.transfer.DirectorySink
import app.grabdrop.core.transfer.IncomingContext
import app.grabdrop.core.util.Sha256
import java.awt.Color
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.RenderingHints
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.security.SecureRandom
import java.util.Arrays
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Beaming by light, to and from this computer: no network, no Bluetooth, nothing but a screen and a
 * camera. The same records and fountain code as the phone app (see core's beam package).
 */
internal object BeamCommands {
    private fun emit(event: String, fields: Map<String, Any?>) {
        println(Json.stringify(LinkedHashMap<String, Any?>().apply { put("event", event); putAll(fields) }))
    }

    /** The FILEs to beam, all in one beam (a bundle when there are several); [extra] bytes more go with them (a seal's tag). */
    private fun itemsFor(opts: Options, extra: Int = 0): List<BeamItem> {
        if (opts.positional.isEmpty()) throw UsageException("give the FILE (or FILEs) to beam")
        if (opts.positional.size > BeamBundle.MAX_ITEMS) throw UsageException("at most ${BeamBundle.MAX_ITEMS} files in one beam")
        val files = opts.positional.map { path -> File(path).also { if (!it.isFile) throw UsageException("$path is not a file") } }
        val types = files.map { it.name to (MimeTypes.mimeForName(it.name) ?: "application/octet-stream") }
        if (files.sumOf { it.length() } + BeamBundle.overhead(types) + extra > Beam.MAX_BYTES) throw UsageException("at most ${Beam.MAX_BYTES / 1_000_000} MB can be beamed")
        return files.zip(types).map { (file, t) -> BeamItem(file.name, t.second, file.readBytes()) }
    }

    private fun labelOf(items: List<BeamItem>) = if (items.size == 1) items[0].name else "${items.size} files"

    /** A 32-byte key given in hex on the command line. */
    private fun key32(opts: Options, name: String): ByteArray? {
        val hex = opts.string(name) ?: return null
        if (!Regex("[0-9a-fA-F]{64}").matches(hex)) throw UsageException("--$name takes 64 hex digits (a 32-byte key)")
        return ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    /** One frame as a phone's beaming screen shows it: white, the same whole pixels per cell, centred. */
    internal fun render(grid: LightGrid, cells: IntArray, width: Int, height: Int): BufferedImage {
        val px = IntArray(width * height)
        Arrays.fill(px, 0xFFFFFF)
        val cell = min(width / (grid.columns + 4), height / (grid.rows + 4)).coerceAtLeast(1)
        val left = (width - grid.columns * cell) / 2
        val top = (height - grid.rows * cell) / 2
        for (y in 0 until grid.rows) for (x in 0 until grid.columns) {
            val c = cells[y * grid.columns + x] and 0xFFFFFF
            for (dy in 0 until cell) {
                val at = (top + y * cell + dy) * width + left + x * cell
                Arrays.fill(px, at, at + cell, c)
            }
        }
        return BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).also { it.setRGB(0, 0, width, height, px, 0, width) }
    }

    /** `beam-frames`: the frames a phone of the given screen would show, as numbered PNGs. */
    fun frames(opts: Options): Int {
        val items = itemsFor(opts, if (opts.string("for") != null) BeamSeal.OVERHEAD else 0)
        val width = opts.int("width", 1080)
        val height = opts.int("height", 2400)
        val cell = opts.int("cell", 13)
        if (cell < 2 || width < 16 || height < 16) throw UsageException("--cell must be 2 or more, and the screen at least 16 pixels a side")
        val grid = LightGrid.forScreen(width, height, cell)
        if (grid.codewords == 0) throw UsageException("cells of $cell px on a ${width}x$height screen leave no room for a whole block: use smaller cells")
        val out = File(opts.string("out") ?: "beam-frames").apply { mkdirs() }
        val stream = opts.int("stream", SecureRandom().nextInt())
        val receiver = key32(opts, "for")
        val bundle = BeamBundle.pack(items)
        val sealed = receiver?.let { BeamSeal.seal(bundle, stream) }
        val blob = sealed?.ciphertext ?: bundle
        val sender = BeamSender(blob, stream, sealed = sealed != null)
        if (sealed != null) sender.setKey(BeamSeal.keyRecord(sealed, stream, receiver!!) ?: throw UsageException("--for is not a usable key"))
        val count = opts.int("frames", ceil(sender.symbols * 2.0 / grid.codewords).toInt() + 30)
        repeat(count) { f ->
            val cells = LightEncoder.cells(grid, sender.nextRecords(grid.codewords).map { it.toCodeword() })
            ImageIO.write(render(grid, cells, width, height), "png", File(out, "frame-%05d.png".format(f)))
        }
        emit(
            "frames",
            mapOf(
                "count" to count, "dir" to out.path, "columns" to grid.columns, "rows" to grid.rows,
                "codewordsPerFrame" to grid.codewords, "symbols" to sender.symbols, "bytes" to blob.size, "items" to items.size, "sealed" to (sealed != null),
                "sha256" to (if (items.size == 1) Sha256.hex(items[0].data) else null),
            ),
        )
        return 0
    }

    /**
     * `beam-key-frame`: the frame a catching phone shows face up under a beaming one, its key by light
     * (--key: its secret in hex), as a PNG of a WxH screen.
     */
    fun keyFrame(opts: Options): Int {
        val secret = key32(opts, "key") ?: throw UsageException("give --key SECRET (64 hex digits)")
        val width = opts.int("width", 1080)
        val height = opts.int("height", 2400)
        if (width < 64 || height < 64) throw UsageException("the screen is at least 64 pixels a side")
        val keys = BeamKeys(secret)
        val (grid, cells) = BeamKeyLight.frame(keys, width, height)
        val out = File(opts.string("out") ?: "key-frame.png")
        out.absoluteFile.parentFile?.mkdirs()
        ImageIO.write(render(grid, cells, width, height), "png", out)
        emit("key_frame", mapOf("file" to out.path, "columns" to grid.columns, "rows" to grid.rows, "public" to keys.public.joinToString("") { "%02x".format(it) }))
        return 0
    }

    /**
     * `beam-read`: catches a beam from pictures (files or folders of them, in name order) or from raw
     * RGB frames on standard input (`--raw WxH`, as ffmpeg writes them from a webcam or a video), and
     * saves the item into --out.
     */
    fun read(opts: Options, input: InputStream = System.`in`): Int {
        val out = File(opts.string("out") ?: ".")
        val decoder = LightDecoder()
        // This computer's one-time key for sealed beams (--key sets it: a test that sealed a beam for it).
        val keys = key32(opts, "key")?.let { BeamKeys(it) } ?: BeamKeys()
        val receiver = BeamReceiver(keys)
        val watch = BeamWatch()
        val quiet = opts.flag("quiet")
        // --offers: also report keys shown by light (a catching phone's screen), once each.
        val offers = opts.flag("offers")
        val offered = HashSet<String>()
        val speaker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "grabdrop-chime").apply { isDaemon = true } }
        var frames = 0
        var framesRead = 0
        var records = 0
        val started = System.nanoTime()
        fun take(image: ArrayImage): Boolean {
            frames++
            val result = decoder.decode(image)
            if (result.records.isNotEmpty()) framesRead++
            var added = 0
            for (r in result.records) {
                if (offers) BeamKeyLight.offered(r)?.let { k ->
                    val hex = k.joinToString("") { "%02x".format(it) }
                    if (offered.add(hex)) emit("key_offer", mapOf("public" to hex))
                }
                if (receiver.add(r)) added++
            }
            records += added
            val now = (System.nanoTime() - started) / 1_000_000
            if (!receiver.isComplete) watch.onFrame(result, added, receiver.stream, now)?.let { m ->
                emit("answer", mapOf("kind" to m.kind.name, "extra" to m.extra, "cellPx" to Math.round(result.cellPx * 10) / 10.0))
                if (!quiet) speaker.execute { DesktopSound.play(m) }
            }
            // A sealed beam waits for this computer's key: chimed (nine chimes), and again while it has not come.
            val key = if (receiver.isComplete) emptyList() else watch.keyChimes(receiver.needsKey, keys, now)
            if (key.isNotEmpty()) {
                emit("answer", mapOf("kind" to "KEY", "chimes" to key.size))
                if (!quiet) speaker.execute { DesktopSound.play(*key.toTypedArray()) }
            }
            if (frames % 30 == 0) {
                emit("progress", mapOf("frames" to frames, "framesRead" to framesRead, "records" to records, "progress" to Math.round(receiver.progress * 1000) / 1000.0, "bytes" to receiver.length, "sealed" to receiver.sealed))
            }
            return receiver.isComplete
        }
        val raw = opts.string("raw")
        if (raw != null) {
            val size = Regex("(\\d+)x(\\d+)").matchEntire(raw) ?: throw UsageException("--raw takes WIDTHxHEIGHT, as 1280x720")
            val w = size.groupValues[1].toInt()
            val h = size.groupValues[2].toInt()
            if (w !in 16..8192 || h !in 16..8192) throw UsageException("--raw $raw is not a frame size")
            val data = DataInputStream(input.buffered(1 shl 20))
            val buf = ByteArray(w * h * 3)
            val px = IntArray(w * h)
            while (true) {
                try {
                    data.readFully(buf)
                } catch (e: EOFException) {
                    break
                }
                for (i in 0 until w * h) {
                    px[i] = (0xFF shl 24) or ((buf[3 * i].toInt() and 0xff) shl 16) or ((buf[3 * i + 1].toInt() and 0xff) shl 8) or (buf[3 * i + 2].toInt() and 0xff)
                }
                if (take(ArrayImage(w, h, px))) break
            }
        } else {
            val pictures = setOf("png", "jpg", "jpeg", "bmp")
            val files = opts.positional.flatMap { p ->
                val f = File(p)
                if (f.isDirectory) f.listFiles { x -> x.isFile && x.extension.lowercase() in pictures }.orEmpty().sortedBy { it.name } else listOf(f)
            }
            if (files.isEmpty()) throw UsageException("beam-read needs pictures, a folder of them, or --raw WxH frames on standard input")
            for (f in files) {
                val img = ImageIO.read(f) ?: continue
                if (take(ArrayImage(img.width, img.height, img.getRGB(0, 0, img.width, img.height, null, 0, img.width)))) break
            }
        }
        val seconds = Math.round((System.nanoTime() - started) / 1e7) / 100.0
        val counts = mapOf("frames" to frames, "framesRead" to framesRead, "records" to records, "seconds" to seconds)
        val blob = receiver.result()
        if (blob == null) {
            emit("incomplete", counts + mapOf("progress" to Math.round(receiver.progress * 1000) / 1000.0, "bytes" to receiver.length, "sealed" to receiver.sealed, "locked" to receiver.locked))
            return 1
        }
        val items = BeamBundle.unpack(blob)
        if (items == null) {
            emit("damaged", counts)
            return 1
        }
        // Saved the way caught drops are: safe, unique names, each type checked against its bytes.
        val id = UUID.randomUUID().toString()
        val sink = DirectorySink(out)
        for ((i, item) in items.withIndex()) {
            val snippet = BeamItem.isSnippet(item.mime)
            val writer = sink.open(IncomingContext(id, id, "beam", "beam"), ItemMeta(i, item.name, if (snippet) "text/plain" else item.mime, item.data.size.toLong(), snippet))
            writer.write(item.data, 0, item.data.size)
            val saved = writer.commit()
            emit("received", mapOf("name" to item.name, "mime" to item.mime, "size" to item.data.size, "sha256" to Sha256.hex(item.data), "file" to saved.location) + counts)
        }
        // The phone that beamed it hears "caught it" and stops (twice, in case one is drowned out).
        // Preempt any queued or in-progress KEY chimes so CAUGHT never collides with an open audio line.
        speaker.shutdownNow()
        speaker.awaitTermination(1, TimeUnit.SECONDS)
        val stream = receiver.stream
        if (!quiet && stream != null) {
            val m = Chime.Message(Chime.Kind.CAUGHT, stream, 100)
            emit("answered", mapOf("played" to DesktopSound.play(m, m)))
        }
        return 0
    }

    /** `beam`: this computer's screen beams FILE to a phone's camera until the window is closed. */
    fun window(opts: Options): Int {
        if (GraphicsEnvironment.isHeadless()) {
            System.err.println("There is no screen here to beam from.")
            return 1
        }
        val private = opts.flag("private")
        val items = itemsFor(opts, if (private) BeamSeal.OVERHEAD else 0)
        if (private && opts.flag("no-listen")) throw UsageException("a --private beam hears the phone's key on the microphone: drop --no-listen")
        val stream = generateSequence { SecureRandom().nextInt() }.first { it != 0 }
        val bundle = BeamBundle.pack(items)
        val sealed = if (private) BeamSeal.seal(bundle, stream) else null
        val blob = sealed?.ciphertext ?: bundle
        val label = labelOf(items)
        val cellPx = opts.int("cell", 12)
        if (cellPx !in 2..64) throw UsageException("--cell takes 2 to 64")
        val fps = opts.int("fps", 20).coerceIn(1, 30)
        // The closed loop: the phone's answers resize the cells, never past what the window can carry.
        val pacer = BeamPacer(cellPx, 5, 32)
        val seconds = opts.int("seconds", 0)
        val closed = CountDownLatch(1)
        lateinit var panel: BeamPanel
        SwingUtilities.invokeAndWait {
            panel = BeamPanel(
                blob,
                "Beaming $label (${items.sumOf { it.data.size }} bytes)${if (sealed != null) ", private" else ""}. Point the phone's camera here: GrabDrop > Catch beam. Esc stops.",
                pacer.cellPx, stream, sealed != null,
            )
            val frame = JFrame("GrabDrop beam: $label")
            frame.contentPane = panel
            frame.defaultCloseOperation = JFrame.DISPOSE_ON_CLOSE
            frame.addWindowListener(object : WindowAdapter() {
                override fun windowClosed(e: WindowEvent) {
                    panel.stop()
                    closed.countDown()
                }
            })
            frame.addKeyListener(object : KeyAdapter() {
                override fun keyPressed(e: KeyEvent) {
                    if (e.keyCode == KeyEvent.VK_ESCAPE) frame.dispose()
                }
            })
            frame.setSize(1280, 800)
            frame.extendedState = JFrame.MAXIMIZED_BOTH
            frame.isVisible = true
            Timer(1000 / fps) { panel.next() }.apply { isCoalesce = true }.start()
            emit("beaming", mapOf("name" to label, "bytes" to blob.size, "symbols" to panel.symbols, "fps" to fps, "sealed" to (sealed != null)))
        }
        var caught = false
        var twoKeys = false
        val keyEar = BeamKeyListener()
        val ear = if (opts.flag("no-listen")) null else DesktopSound.listen { m ->
            if (m.kind == Chime.Kind.KEY) {
                val keys = if (sealed != null && !twoKeys && !caught) keyEar.on(m) else emptyList()
                if (keys.isNotEmpty() && keyEar.heard.size == 1) {
                    val key = keys.single()
                    BeamSeal.keyRecord(sealed!!, stream, key)?.let { panel.setKey(it) }
                    emit("key_heard", mapOf("fingerprint" to Sha256.hex(BeamSeal.fingerprint(key))))
                    SwingUtilities.invokeLater { panel.note("Sealed for the phone that answered.") }
                } else if (keys.isNotEmpty()) {
                    // Two phones answered (or one is an impostor): a private beam opens for one phone only.
                    twoKeys = true
                    emit("two_keys", emptyMap())
                    SwingUtilities.invokeLater {
                        panel.note("Two phones answered, so it stopped. Beam again.")
                        Timer(2_500) { SwingUtilities.getWindowAncestor(panel)?.dispose() }.apply { isRepeats = false }.start()
                    }
                }
                return@listen
            }
            val anyBeam = m.kind == Chime.Kind.GROW && m.stream == BeamWatch.ANY_STREAM
            if (m.stream != panel.stream && !anyBeam) return@listen
            if (m.kind == Chime.Kind.SEEN || m.kind == Chime.Kind.GROW) {
                emit(m.kind.name.lowercase(), mapOf("extra" to m.extra))
                pacer.limit(panel.largestCellPx())?.let { panel.cellPx = it }
                pacer.on(m)?.let { px ->
                    panel.cellPx = px
                    emit("resized", mapOf("cellPx" to px))
                }
                if (m.kind == Chime.Kind.SEEN) SwingUtilities.invokeLater { panel.note("The phone sees the beam. Hold still.") }
            } else if (m.kind == Chime.Kind.CAUGHT && !caught) {
                caught = true
                emit("caught", mapOf("name" to label))
                SwingUtilities.invokeLater {
                    panel.note("Caught on the phone. Closing.")
                    Timer(1_500) { SwingUtilities.getWindowAncestor(panel)?.dispose() }.apply { isRepeats = false }.start()
                }
            }
        }
        emit("listening", mapOf("microphone" to (ear != null)))
        if (sealed != null && ear == null) {
            System.err.println("A private beam needs a microphone to hear the phone's key, and none could be opened.")
            SwingUtilities.invokeAndWait { SwingUtilities.getWindowAncestor(panel)?.dispose() }
            return 1
        }
        val stopped = if (seconds > 0) closed.await(seconds.toLong(), TimeUnit.SECONDS) else closed.await().let { true }
        if (!stopped) SwingUtilities.invokeAndWait { SwingUtilities.getWindowAncestor(panel)?.dispose() }
        ear?.stop()
        emit("stopped", mapOf("framesShown" to panel.shown, "caught" to caught))
        return if (caught || ear == null) 0 else 3
    }
}

/**
 * The beam on this computer's screen: a header line, then frames made ahead on a background thread and
 * swapped on a timer, each cell drawn as a square of whole pixels without smoothing.
 */
internal class BeamPanel(blob: ByteArray, private var header: String, cellPx: Int, val stream: Int = SecureRandom().nextInt(), sealed: Boolean = false) : JPanel() {
    /** Cell size now; the phone's answers change it, and the next frame is made at the new size. */
    @Volatile var cellPx = cellPx

    private val sender = BeamSender(blob, stream, sealed)

    /** A sealed beam's key record, beamed from the next frame on. */
    fun setKey(payload: ByteArray) = sender.setKey(payload)
    private class Frame(val grid: LightGrid, val image: BufferedImage)
    private val ready = ArrayBlockingQueue<Frame>(3)
    @Volatile private var grid: LightGrid? = null
    @Volatile private var running = true
    private var current: Frame? = null
    val symbols = sender.symbols

    @Volatile var shown = 0
        private set

    private val producer = Thread({
        try {
            while (running) {
                val g = grid
                if (g == null) {
                    Thread.sleep(20)
                    continue
                }
                val cells = LightEncoder.cells(g, sender.nextRecords(g.codewords).map { it.toCodeword() })
                val image = BufferedImage(g.columns, g.rows, BufferedImage.TYPE_INT_RGB).also { it.setRGB(0, 0, g.columns, g.rows, cells, 0, g.columns) }
                while (running && !ready.offer(Frame(g, image), 50, TimeUnit.MILLISECONDS)) Unit
            }
        } catch (e: InterruptedException) {
            // Stopping.
        }
    }, "grabdrop-beam").apply { isDaemon = true; start() }

    init {
        background = Color.WHITE
        isDoubleBuffered = true
    }

    private fun codeTop() = HEADER_PX

    /** Next frame, on the Swing thread; a frame made for an older window size is skipped. */
    fun next() {
        val want = LightGrid.forScreen(max(1, width), max(1, height - codeTop()), cellPx)
        if (grid?.columns != want.columns || grid?.rows != want.rows) {
            grid = want
            ready.clear()
        }
        val f = ready.poll() ?: return
        if (f.grid.columns != want.columns || f.grid.rows != want.rows) return
        current = f
        shown++
        repaint()
    }

    fun stop() {
        running = false
        producer.interrupt()
    }

    /** The largest cells the window can draw that still carry two whole codewords a frame. */
    fun largestCellPx(): Int {
        val w = width
        val h = height - codeTop()
        if (w <= 0 || h <= 0) return cellPx
        var px = 4
        while (px < 64 && LightGrid.forScreen(w, h, px + 1).codewords >= 2) px++
        return px
    }

    /** Replaces the header line (the phone's answers), on the Swing thread. */
    fun note(text: String) {
        header = text
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g as Graphics2D
        g2.color = Color.WHITE
        g2.fillRect(0, 0, width, height)
        g2.color = Color.DARK_GRAY
        g2.font = Font(Font.SANS_SERIF, Font.PLAIN, 15)
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g2.drawString(header, 16, 26)
        val f = current ?: return
        draw(g2, f.grid, f.image, width, height - codeTop(), codeTop())
    }

    companion object {
        const val HEADER_PX = 40

        /** Draws a frame image (one pixel per cell) scaled up by whole pixels, centred in the area. */
        fun draw(g2: Graphics2D, grid: LightGrid, image: BufferedImage, width: Int, height: Int, top: Int) {
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF)
            val cell = min(width / (grid.columns + 4), height / (grid.rows + 4)).coerceAtLeast(1)
            val left = (width - grid.columns * cell) / 2
            val y = top + (height - grid.rows * cell) / 2
            g2.drawImage(image, left, y, grid.columns * cell, grid.rows * cell, null)
        }
    }
}
