package app.grabdrop.cli

import app.grabdrop.core.beam.ArrayImage
import app.grabdrop.core.beam.BeamItem
import app.grabdrop.core.beam.BeamSender
import app.grabdrop.core.beam.LightDecoder
import app.grabdrop.core.beam.LightEncoder
import app.grabdrop.core.beam.LightGrid
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BeamCommandsTest {
    private fun tempDir(): File = Files.createTempDirectory("grabdrop-beam").toFile().also { it.deleteOnExit() }
    private fun bytes(n: Int, seed: Long) = ByteArray(n).also { Random(seed).nextBytes(it) }

    @Test
    fun framesWrittenAsPicturesAreCaughtByteForByte() {
        val dir = tempDir()
        val file = File(dir, "notes 2026.pdf").apply { writeBytes(bytes(9_000, 1)) }
        val frames = File(dir, "frames")
        assertEquals(0, BeamCommands.frames(Options.parse(listOf("--width", "720", "--height", "1280", "--cell", "10", "--out", frames.path, file.path))))
        val out = File(dir, "caught")
        assertEquals(0, BeamCommands.read(Options.parse(listOf("--quiet", "--out", out.path, frames.path))))
        val caught = out.listFiles { f -> f.isFile }.orEmpty().single()
        assertEquals("notes 2026.pdf", caught.name)
        assertContentEquals(file.readBytes(), caught.readBytes())
    }

    @Test
    fun severalFilesGoInOneBeamAndAllArrive() {
        val dir = tempDir()
        val photo = File(dir, "a.jpg").apply { writeBytes(bytes(7_000, 21)) }
        val notes = File(dir, "notes.txt").apply { writeText("by light, both of them") }
        val frames = File(dir, "frames")
        assertEquals(0, BeamCommands.frames(Options.parse(listOf("--width", "720", "--height", "1280", "--cell", "10", "--out", frames.path, photo.path, notes.path))))
        val out = File(dir, "caught")
        assertEquals(0, BeamCommands.read(Options.parse(listOf("--quiet", "--out", out.path, frames.path))))
        val caught = out.listFiles { f -> f.isFile }.orEmpty().associateBy { it.name }
        assertEquals(setOf("a.jpg", "notes.txt"), caught.keys)
        assertContentEquals(photo.readBytes(), caught.getValue("a.jpg").readBytes())
        assertEquals("by light, both of them", caught.getValue("notes.txt").readText())
    }

    /** A private beam's frames, sealed for one key: caught whole with that key, locked without it. */
    @Test
    fun aPrivateBeamOpensOnlyWithTheKeyItWasSealedFor() {
        val dir = tempDir()
        val file = File(dir, "contract.pdf").apply { writeBytes(bytes(8_000, 31)) }
        val secret = ByteArray(32) { (it * 7 + 3).toByte() }
        val public = app.grabdrop.core.beam.X25519.publicKey(secret)
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        val frames = File(dir, "frames")
        assertEquals(0, BeamCommands.frames(Options.parse(listOf("--width", "720", "--height", "1280", "--cell", "10", "--for", hex(public), "--out", frames.path, file.path))))
        val opened = File(dir, "opened")
        assertEquals(0, BeamCommands.read(Options.parse(listOf("--quiet", "--key", hex(secret), "--out", opened.path, frames.path))))
        assertContentEquals(file.readBytes(), opened.listFiles { f -> f.isFile }.orEmpty().single().readBytes())
        // Anyone else who films the same frames (their own one-time key) gets nothing saved.
        val bystander = File(dir, "bystander")
        assertEquals(1, BeamCommands.read(Options.parse(listOf("--quiet", "--out", bystander.path, frames.path))))
        assertTrue(bystander.listFiles { f -> f.isFile }.isNullOrEmpty(), "nothing saved without the key")
    }

    /** Raw RGB frames on standard input, as ffmpeg pipes them from a webcam, with frames missed. */
    @Test
    fun rawFramesOnStandardInputAreCaught() {
        val item = BeamItem("clip.bin", "application/octet-stream", bytes(6_000, 2))
        val grid = LightGrid.forScreen(640, 360, 6)
        val sender = BeamSender(item.pack(), 77)
        val stream = ByteArrayOutputStream()
        val random = Random(2)
        repeat(60) {
            val cells = LightEncoder.cells(grid, sender.nextRecords(grid.codewords).map { it.toCodeword() })
            if (random.nextDouble() < 0.25) return@repeat  // the camera missed this one
            val img = BeamCommands.render(grid, cells, 640, 360)
            for (y in 0 until 360) for (x in 0 until 640) {
                val c = img.getRGB(x, y)
                stream.write(c shr 16 and 0xff); stream.write(c shr 8 and 0xff); stream.write(c and 0xff)
            }
        }
        val out = tempDir()
        assertEquals(0, BeamCommands.read(Options.parse(listOf("--quiet", "--out", out.path, "--raw", "640x360")), ByteArrayInputStream(stream.toByteArray())))
        assertContentEquals(item.data, out.listFiles { f -> f.isFile }.orEmpty().single().readBytes())
    }

    @Test
    fun aBeamThatNeverCompletesSaysSoAndSavesNothing() {
        val item = BeamItem("big.bin", "application/octet-stream", bytes(50_000, 3))
        val grid = LightGrid.forScreen(640, 360, 6)
        val sender = BeamSender(item.pack(), 5)
        val stream = ByteArrayOutputStream()
        repeat(2) {
            val img = BeamCommands.render(grid, LightEncoder.cells(grid, sender.nextRecords(grid.codewords).map { it.toCodeword() }), 640, 360)
            for (y in 0 until 360) for (x in 0 until 640) {
                val c = img.getRGB(x, y)
                stream.write(c shr 16 and 0xff); stream.write(c shr 8 and 0xff); stream.write(c and 0xff)
            }
        }
        val out = tempDir()
        assertEquals(1, BeamCommands.read(Options.parse(listOf("--quiet", "--out", out.path, "--raw", "640x360")), ByteArrayInputStream(stream.toByteArray())))
        assertTrue(out.listFiles { f -> f.isFile }.orEmpty().isEmpty())
    }

    /** A name from the other side never steers where the file lands. */
    @Test
    fun aHostileNameStaysInsideTheFolder() {
        val dir = tempDir()
        val item = BeamItem("../../escape.txt", "text/plain", "hello".toByteArray())
        val grid = LightGrid.forScreen(720, 1280, 10)
        val sender = BeamSender(item.pack(), 9)
        val frames = File(dir, "frames").apply { mkdirs() }
        repeat(4) { f ->
            val img = BeamCommands.render(grid, LightEncoder.cells(grid, sender.nextRecords(grid.codewords).map { it.toCodeword() }), 720, 1280)
            javax.imageio.ImageIO.write(img, "png", File(frames, "f$f.png"))
        }
        val out = File(dir, "caught")
        assertEquals(0, BeamCommands.read(Options.parse(listOf("--quiet", "--out", out.path, frames.path))))
        val saved = out.listFiles { f -> f.isFile }.orEmpty().single()
        assertEquals(out.canonicalFile, saved.canonicalFile.parentFile)
        assertEquals("hello", saved.readText())
        assertTrue(!File(dir.parentFile, "escape.txt").exists())
    }

    /** What the beam window paints reads back: the window's drawing, offscreen. */
    @Test
    fun theWindowsDrawingReadsBack() {
        val item = BeamItem("a.txt", "text/plain", bytes(3_000, 4))
        val width = 1366
        val height = 728 - BeamPanel.HEADER_PX
        val grid = LightGrid.forScreen(width, height, 12)
        val sender = BeamSender(item.pack(), 11)
        val cells = LightEncoder.cells(grid, sender.nextRecords(grid.codewords).map { it.toCodeword() })
        val frame = BufferedImage(grid.columns, grid.rows, BufferedImage.TYPE_INT_RGB).also { it.setRGB(0, 0, grid.columns, grid.rows, cells, 0, grid.columns) }
        val screen = BufferedImage(width, height + BeamPanel.HEADER_PX, BufferedImage.TYPE_INT_RGB)
        val g = screen.createGraphics()
        g.color = java.awt.Color.WHITE
        g.fillRect(0, 0, screen.width, screen.height)
        BeamPanel.draw(g, grid, frame, width, height, BeamPanel.HEADER_PX)
        g.dispose()
        val result = LightDecoder().decode(ArrayImage(screen.width, screen.height, screen.getRGB(0, 0, screen.width, screen.height, null, 0, screen.width)))
        assertEquals(grid.codewords, result.records.size, "every codeword of the drawn frame reads back")
    }
}
