// PC(점검 서버)에서 앱과 똑같은 번역 코드(PageCore.kt)를 돌려, 결과를 원본 위에 그려 저장합니다.
// usage: java -cp h.jar:json.jar MainKt IN_DIR OUT_DIR   (GEMINI_KEY, MODE 환경 변수)
import com.example.mangalens.*
import java.awt.*
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

fun jpeg(img: BufferedImage, area: Box, maxSide: Int = 1800): String {
    val sub = img.getSubimage(area.l, area.t, area.w, area.h)
    val scale = maxSide.toDouble() / maxOf(sub.width, sub.height)
    val rgb = BufferedImage(
        if (scale < 1) (sub.width * scale).toInt().coerceAtLeast(1) else sub.width,
        if (scale < 1) (sub.height * scale).toInt().coerceAtLeast(1) else sub.height, BufferedImage.TYPE_INT_RGB
    )
    rgb.createGraphics().apply {
        setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        drawImage(sub, 0, 0, rgb.width, rgb.height, null); dispose()
    }
    val out = ByteArrayOutputStream(64 * 1024)
    val w = ImageIO.getImageWritersByFormatName("jpeg").next()
    w.output = ImageIO.createImageOutputStream(out)
    w.write(null, IIOImage(rgb, null, null), w.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = 0.85f })
    w.dispose()
    return Base64.getEncoder().encodeToString(out.toByteArray())
}

fun draw(img: BufferedImage, shown: List<Found>, file: File) {
    val canvas = BufferedImage(img.width, img.height, BufferedImage.TYPE_INT_RGB)
    val g = canvas.createGraphics()
    g.drawImage(img, 0, 0, null)
    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    for (f in shown) {
        val b = f.box
        g.color = Color(255, 255, 255, 240); g.fillRoundRect(b.l, b.t, b.w, b.h, 8, 8)
        g.color = Color(230, 40, 40); g.stroke = BasicStroke(2f); g.drawRoundRect(b.l, b.t, b.w, b.h, 8, 8)
        g.color = Color.BLACK
        // 가로로 줄바꿈해 상자 안에 들어가는 가장 큰 글씨로 그립니다. (점검용이라 세로쓰기는 하지 않습니다)
        var size = minOf(f.glyph, 48).coerceAtLeast(10)
        while (size >= 9) {
            g.font = Font("Noto Sans CJK KR", Font.BOLD, size)
            val fm = g.fontMetrics
            val rows = mutableListOf<String>()
            var cur = ""
            for (ch in f.korean) {
                if (fm.stringWidth(cur + ch) > b.w - 4 && cur.isNotEmpty()) { rows.add(cur); cur = "" }
                cur += ch
            }
            if (cur.isNotEmpty()) rows.add(cur)
            if (rows.size * fm.height <= b.h || size == 9) {
                var y = b.t + (b.h - rows.size * fm.height) / 2 + fm.ascent
                for (r in rows) { g.drawString(r, b.l + (b.w - fm.stringWidth(r)) / 2, y); y += fm.height }
                break
            }
            size--
        }
    }
    g.dispose()
    ImageIO.write(canvas, "png", file)
}

fun main(args: Array<String>) {
    val inDir = File(args[0]); val outDir = File(args[1]).apply { mkdirs() }
    val log = File(outDir, "log.txt").printWriter()
    fun say(s: String) { println(s); log.println(s); log.flush() }
    val engine = GeminiPages { say("  · $it") }
    engine.keys = System.getenv("GEMINI_KEY").orEmpty().split(Regex("[\\s,]+")).filter { it.length > 8 }
    engine.mode = System.getenv("MODE") ?: "auto"
    val summary = StringBuilder("page\tblocks\tseconds\tfirst\tmodel\ttrail\n")
    val files = inDir.listFiles { f -> f.name.endsWith(".png") || f.name.endsWith(".jpg") }!!.sortedBy { it.name }
    var site = ""
    for (file in files) {
        val img = ImageIO.read(file)
        // 사이트가 바뀌면 앞 사이트의 이름·문맥을 잊습니다.
        val s = file.name.substringBefore("-p")
        if (s != site) { site = s; engine.glossary = "" }
        val screen = Box(0, 0, img.width, img.height)
        val board = Board(screen)
        val t0 = System.currentTimeMillis()
        var first = -1L
        say("== ${file.name} ${img.width}x${img.height}")
        val split = System.getenv("SPLIT") == "1"
        for (attempt in 1..3) {
            try {
                val emit: (Found) -> Unit = { f ->
                    if (first < 0) first = System.currentTimeMillis() - t0
                    val ok = board.accept(f, emptyList())
                    say("  ${if (ok != null) "ADD " else "SKIP"} ${f.box} v=${if (f.vertical) 1 else 0} '${f.source.replace("\n", " ")}' → '${f.korean.replace("\n", " ")}'")
                }
                val tall = screen.h >= screen.w * 1.3
                if (split) engine.pageSplit(screen, { jpeg(img, it, if (tall) 1440 else 1800) }, emit) else engine.page(Picture(jpeg(img, screen, 1800), screen), emit)
                break
            } catch (e: ApiException) {
                say("  ERROR ${e.code} ${e.message} (wait ${engine.waitMs()}ms)")
                // 분당 한도에 걸렸으면 풀릴 때까지 기다렸다가 다시 합니다. (앱도 자동으로 다시 시도합니다)
                val w = engine.waitMs()
                if (e.code != 429 || w > 150_000) break
                Thread.sleep(w + 1000)
            } catch (e: Exception) {
                say("  ERROR ${e.javaClass.simpleName} ${e.message}"); break
            }
        }
        val secs = (System.currentTimeMillis() - t0) / 100 / 10.0
        say("  => ${board.shown.size} blocks ${secs}s first=${first}ms ${engine.lastTrail}")
        summary.append("${file.name}\t${board.shown.size}\t$secs\t$first\t${engine.lastModel}\t${engine.lastTrail}\n")
        draw(img, board.shown, File(outDir, file.nameWithoutExtension + "-ko.png"))
        Thread.sleep(2500)
        Thread.sleep(2500)
    }
    File(outDir, "summary.tsv").writeText(summary.toString())
    log.close()
}
