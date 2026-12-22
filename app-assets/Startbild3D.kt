package de.feuerwehrverein.grossjena.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LightingColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.provider.Settings
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import de.feuerwehrverein.grossjena.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Startbild als 3D-Animation (Alex 22.12.2026): Das Vereinslogo dreht sich als Münze herein, das Feuerwehrauto kommt
 * kurz heraus und kehrt zurück, danach fliegt der Vereinsname herein. Antippen überspringt.
 *
 * [fertig] wird genau dann gerufen, wenn das Startbild verschwinden soll.
 */
@Composable
fun Startbild3D(name: String, fertig: () -> Unit) {
    val kontext = LocalContext.current
    val besitzer = LocalLifecycleOwner.current
    val ende by rememberUpdatedState(fertig)
    // Überlebt das Drehen des Handys: Die Animation läuft weiter und beginnt nicht von vorn
    var zeit by rememberSaveable { mutableFloatStateOf(0f) }
    var bild by remember { mutableStateOf<StartZeichnung?>(null) }
    val ton = remember { StartTon.Spieler() }

    LaunchedEffect(Unit) {
        val bewegt = Settings.Global.getFloat(kontext.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
        val vonVorn = zeit == 0f
        val geladen = withContext(Dispatchers.IO) {
            if (bewegt && vonVorn) ton.laden(kontext)
            runCatching { StartZeichnung(kontext) }.getOrNull()
        }
        bild = geladen
        if (geladen == null || !bewegt) {
            // Animationen am Handy abgeschaltet (oder Bilder nicht lesbar): ruhiges Standbild
            zeit = StartZeichnung.DAUER
            delay(1500)
        } else {
            ton.start()
            val beginn = withFrameNanos { it } - (zeit * 1e9f).toLong()
            while (zeit < StartZeichnung.DAUER) withFrameNanos { zeit = min((it - beginn) / 1e9f, StartZeichnung.DAUER) }
        }
        ende()
    }
    DisposableEffect(besitzer) {
        val beobachter = LifecycleEventObserver { _, ereignis -> if (ereignis == Lifecycle.Event.ON_STOP) ton.stopp() }
        besitzer.lifecycle.addObserver(beobachter)
        onDispose { besitzer.lifecycle.removeObserver(beobachter); ton.stopp() }
    }
    Canvas(
        Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(StartZeichnung.ROT))
            .semantics { contentDescription = name }
            .pointerInput(Unit) { detectTapGestures { ton.stopp(); ende() } },
    ) {
        val z = bild ?: return@Canvas
        drawIntoCanvas { z.zeichnen(it.nativeCanvas, size.width, size.height, density, zeit, name) }
    }
}

/** Ton zum Startbild: einmal je App-Start, nie bei stummem Handy; abschaltbar unter Einstellungen › Über die App. */
object StartTon {
    private const val DATEI = "startbild"
    private const val SCHLUESSEL = "ton"

    /** Nur beim ersten Startbild seit dem Öffnen der App, nicht nach jedem Entsperren. */
    @Volatile private var gespielt = false

    fun an(c: Context) = c.getSharedPreferences(DATEI, Context.MODE_PRIVATE).getBoolean(SCHLUESSEL, true)
    fun setzen(c: Context, an: Boolean) = c.getSharedPreferences(DATEI, Context.MODE_PRIVATE).edit().putBoolean(SCHLUESSEL, an).apply()

    /** Kein Ton bei stumm/Vibration, während eines Anrufs oder wenn schon Musik läuft. */
    private fun erlaubt(c: Context): Boolean {
        val audio = c.getSystemService(AudioManager::class.java) ?: return false
        return an(c) && audio.ringerMode == AudioManager.RINGER_MODE_NORMAL && audio.mode == AudioManager.MODE_NORMAL && !audio.isMusicActive
    }

    class Spieler {
        private var spieler: MediaPlayer? = null
        private var gestoppt = false

        fun laden(c: Context) {
            if (gespielt || !erlaubt(c)) return
            val art = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            val neu = runCatching { MediaPlayer.create(c, R.raw.startton, art, AudioManager.AUDIO_SESSION_ID_GENERATE) }.getOrNull() ?: return
            synchronized(this) { if (gestoppt) neu.release() else spieler = neu }
        }

        fun start() = synchronized(this) {
            spieler?.let { gespielt = true; runCatching { it.start() } }
            Unit
        }

        fun stopp() = synchronized(this) {
            gestoppt = true
            spieler?.release()
            spieler = null
        }
    }
}

/**
 * Zeichnet einen Zeitpunkt der Animation. Alles ist echte Perspektive: Jede Ebene (Logo, Buchstabe …) bekommt eine Matrix
 * aus Drehung und Fluchtpunkt; Dicke entsteht durch mehrere Ebenen hintereinander.
 * Maße in e = 1/130 des Münzradius (bei normaler Größe 1 dp). z zeigt zum Betrachter.
 */
internal class StartZeichnung(kontext: Context) {
    private class V(val x: Float, val y: Float, val z: Float) {
        operator fun plus(o: V) = V(x + o.x, y + o.y, z + o.z)
        operator fun times(f: Float) = V(x * f, y * f, z * f)
    }

    /** 3×3-Drehmatrix, zeilenweise. */
    private class Drehung(val a: V, val b: V, val c: V) {
        operator fun times(v: V) = V(a.x * v.x + a.y * v.y + a.z * v.z, b.x * v.x + b.y * v.y + b.z * v.z, c.x * v.x + c.y * v.y + c.z * v.z)
    }

    /** Ausschnitt des Logos; [links]…[unten] in Bildpunkten des 1024er-Logos. */
    private class Ebene(val bild: Bitmap, val links: Float, val oben: Float, val rechts: Float, val unten: Float)

    /** Ein Blaulicht: erster Blitz, Mitte und Leuchtweite, dazu die blauen Felder (x, y, x, y …) in der Logo-Vorlage. */
    private class Licht(val start: Float, val x: Float, val y: Float, val radius: Float, val felder: List<FloatArray>, val front: Boolean = false)

    private class Buchstabe(val text: String, val stift: Paint, val x: Float, val breite: Float, val y: Float, val u: Float)

    private val logo = ebene(kontext, R.drawable.start3d_logo)
    private val relief = ebene(kontext, R.drawable.start3d_relief)
    private val grund = ebene(kontext, R.drawable.start3d_grund, 358f, 416f, 871f, 851f)
    private val auto = ebene(kontext, R.drawable.start3d_auto, 366f, 424f, 863f, 843f)
    private val trauben = ebene(kontext, R.drawable.start3d_trauben, 384f, 454f, 471f, 588f)
    private val schatten = ebene(kontext, R.drawable.start3d_schatten)
    private val schattenOhne = ebene(kontext, R.drawable.start3d_schatten_ohne)
    private val schattenAuto = ebene(kontext, R.drawable.start3d_schatten_auto)

    private val fett = schrift(kontext, R.font.start_roboto_black)
    private val halbfett = schrift(kontext, R.font.start_roboto_bold)

    private val bildStift = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val stift = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val glanzStift = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lichtStift = Paint(Paint.DITHER_FLAG)
    private val schattenStift = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val scheinStift = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        shader = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(Color.argb(215, 150, 215, 255), Color.argb(165, 40, 140, 255), Color.argb(70, 20, 110, 255), Color.argb(0, 20, 110, 255)),
            floatArrayOf(0f, .25f, .55f, 1f), Shader.TileMode.CLAMP,
        )
    }
    private val weg = Path()
    private val ziel = RectF()
    private val matrix = Matrix()
    private val werte = FloatArray(9)

    // Von der Bildschirmgröße abhängig
    private var fuer = Triple(0f, 0f, 0f)
    private var e = 1f
    private var r = 0f
    private var ry = 0f
    private var mx = 0f
    private var my = 0f
    private var flucht = 0f
    private val oval = RectF()
    private val rundung = Path()

    fun zeichnen(c: Canvas, breite: Float, hoehe: Float, dichte: Float, t: Float, name: String) {
        if (fuer != Triple(breite, hoehe, dichte)) masse(breite, hoehe, dichte)
        // Licht hinter der Münze
        lichtStift.alpha = (255 * teil(t, .2f, 1.7f)).toInt()
        c.drawRect(0f, 0f, breite, hoehe, lichtStift)
        muenze(c, t)
        if (t > SCHRIFT) schriftzug(c, t, name)
    }

    private fun masse(breite: Float, hoehe: Float, dichte: Float) {
        fuer = Triple(breite, hoehe, dichte)
        r = min(130f * dichte, min(breite * .37f, hoehe * .25f))
        ry = r * 573f / 568f
        e = r / 130f
        mx = breite / 2; my = hoehe / 2 - 46 * e; flucht = 900 * e
        oval.set(-r, -ry, r, ry)
        rundung.reset(); rundung.addOval(oval, Path.Direction.CW)
        lichtStift.shader = RadialGradient(mx, my, 300 * e, Color.argb(70, 255, 120, 90), Color.argb(0, 255, 120, 90), Shader.TileMode.CLAMP)
        schattenStift.shader = RadialGradient(
            0f, 0f, r * 1.16f, intArrayOf(Color.argb(120, 40, 0, 0), Color.argb(110, 40, 0, 0), Color.argb(0, 40, 0, 0)), floatArrayOf(0f, .78f, 1f), Shader.TileMode.CLAMP,
        )
        val d = r * .34f
        glanzStift.shader = LinearGradient(-d, -d * .45f, d, d * .45f, intArrayOf(0x00FFFFFF, Color.WHITE, 0x00FFFFFF), null, Shader.TileMode.CLAMP)
    }

    // ---------------------------------------------------------------- Münze

    private fun muenze(c: Canvas, t: Float) {
        val winkelY: Float
        val winkelX: Float
        var groesse = 1f
        if (t < LANDUNG) {
            val rest = 1 - t / LANDUNG
            val u = 1 - rest.pow(2.6f)
            winkelY = misch(-560f, 18f, u); winkelX = misch(24f, -9f, u)
            groesse = misch(.12f, 1f, 1 - rest.pow(2.2f))
        } else if (t < 2.55f) {
            val u = weich(teil(t, LANDUNG, 2.55f))
            winkelY = misch(18f, -15f, u); winkelX = misch(-9f, 7f, u)
        } else {
            val u = weich(teil(t, 2.6f, 3.3f))
            winkelY = misch(-15f, 0f, u); winkelX = misch(7f, 0f, u)
        }
        val erhaben = weich(teil(t, 1.25f, 1.8f)) * (1 - weich(teil(t, 2.75f, 3.3f)))
        val q = muenzDrehung(winkelY, winkelX, groesse)

        c.save()
        c.translate(mx + 6 * e * groesse, my + 16 * e * groesse)
        c.scale(max(abs(q.a.x), .12f), groesse)
        c.drawCircle(0f, 0f, r * 1.16f, schattenStift)
        c.restore()

        rand(c, q, groesse)

        // Beide Seiten tragen das Logo, damit die Schrift nie gespiegelt ist
        val vorn = q.c.z > 0
        val spiegel = if (vorn) 1f else -1f
        val zf = DICKE / 2 * e
        val sicht = abs(q.c.z) / groesse
        if (sicht <= .01f) return
        val x = q * V(spiegel, 0f, 0f)
        val y = q * V(0f, 1f, 0f)
        val vorderseite = q * V(0f, 0f, spiegel * zf)
        val raus = if (vorn) autoRaus(t) else 0f
        val hell = misch(.62f, 1f, min(1f, sicht * 1.05f))
        bild(c, logo, x, y, vorderseite, hell)

        val h = RELIEF * e * erhaben
        if (vorn && (erhaben > .01f || raus > .002f)) {
            if (raus > .002f) bild(c, grund, x, y, vorderseite, hell)
            bild(c, if (raus > .002f) schattenOhne else schatten, x, y, vorderseite, deckung = .55f * erhaben, dx = h * .55f, dy = h * .8f)
            val n = min(10, max(2, (h / (1.5f * e / 3)).toInt()))
            for (i in 1..n) {
                val o = q * V(0f, 0f, zf + h * i / n)
                val dunkel = if (i == n) 1f else .5f
                bild(c, relief, x, y, o, dunkel)
                if (raus <= .002f) { bild(c, auto, x, y, o, dunkel); bild(c, trauben, x, y, o, dunkel) }
            }
        }
        glanz(c, t, winkelY, x, y, vorderseite)
        if (raus > .002f) feuerwehrauto(c, t, q, x, y, vorderseite, raus, zf + h, h)
    }

    /** Silberner Rand: Mantel eines flachen Zylinders, jede Fläche nach ihrer Richtung zum Licht getönt. */
    private fun rand(c: Canvas, q: Drehung, groesse: Float) {
        stift.shader = null; stift.style = Paint.Style.FILL_AND_STROKE; stift.strokeWidth = 1f
        val zf = DICKE / 2 * e
        for (i in 0 until RAND) {
            val w0 = 2 * PI.toFloat() * i / RAND
            val w1 = 2 * PI.toFloat() * (i + 1) / RAND
            val wm = (w0 + w1) / 2
            val n = q * V(cos(wm), sin(wm), 0f) * (1 / groesse)
            if (n.z < -.02f) continue
            val licht = max(0f, -.45f * n.x - .6f * n.y + .66f * n.z)
            val v = min(255f, 70 + 150 * licht + 110 * licht.pow(12))
            stift.color = Color.rgb(v.toInt(), v.toInt(), min(255f, v * 1.04f).toInt())
            weg.rewind()
            ecke(q * V(r * cos(w0), ry * sin(w0), -zf), true)
            ecke(q * V(r * cos(w0), ry * sin(w0), zf), false)
            ecke(q * V(r * cos(w1), ry * sin(w1), zf), false)
            ecke(q * V(r * cos(w1), ry * sin(w1), -zf), false)
            weg.close()
            c.drawPath(weg, stift)
        }
        stift.style = Paint.Style.FILL
    }

    private fun ecke(p: V, erste: Boolean) {
        val f = flucht / (flucht - p.z)
        if (erste) weg.moveTo(mx + p.x * f, my + p.y * f) else weg.lineTo(mx + p.x * f, my + p.y * f)
    }

    /** Glanzstreifen, wandert mit dem Drehwinkel über die Münze. */
    private fun glanz(c: Canvas, t: Float, winkelY: Float, x: V, y: V, o: V) {
        val staerke = (1 - teil(t, 2.7f, 3.2f)) * if (t > 1.2f) .55f else .4f
        if (staerke <= 0f) return
        var phase = (winkelY + 560) % 180
        if (phase > 90) phase -= 180
        val spaet = (winkelY + 1) / 17 * r * 1.25f
        val ort = if (t < LANDUNG) misch(phase / 60 * r, spaet, teil(t, 1.2f, LANDUNG)) else spaet
        c.save()
        c.concat(perspektive(x, y, o, mx, my))
        c.clipPath(rundung)
        c.translate(ort, 0f)
        glanzStift.alpha = (255 * staerke).toInt()
        c.drawRect(-r - ort, -ry, r - ort, ry, glanzStift)
        c.restore()
    }

    /** Das Auto schwenkt am Heck nach vorn und wird dabei größer; die Trauben bleiben davor. */
    private fun feuerwehrauto(c: Canvas, t: Float, q: Drehung, x: V, y: V, o: V, raus: Float, vorn: Float, h: Float) {
        val k = r / 568f
        val heckX = (478 - 627) * k
        val heckY = (905 - 623) * k
        c.save()
        c.concat(perspektive(x, y, o, mx, my))
        c.clipPath(rundung)
        for ((deckung, weit) in SCHATTEN) {
            c.save()
            c.translate(heckX + 13 * e * raus * weit, heckY + 15 * e * raus * weit)
            c.scale(1 + .22f * raus * weit, 1 + .2f * raus * weit)
            c.translate(-heckX, -heckY)
            flach(c, schattenAuto, 1f, deckung * min(1f, raus * 2), 0f, 0f)
            c.restore()
        }
        c.restore()

        val th = Math.toRadians(30.0 * raus).toFloat()
        val s = 1 + .3f * raus
        val ax = V(s * cos(th), 0f, s * sin(th))
        val ay = V(0f, s, 0f)
        val dicke = h + 4 * e * raus
        val n = min(12, max(2, (dicke / (e / 2)).toInt()))
        for (i in 0..n) {
            val tief = dicke * (1 - i.toFloat() / n)
            val og = V(heckX, heckY, vorn) + ax * -heckX + ay * -heckY + V(-sin(th), 0f, cos(th)) * -tief
            bild(c, auto, q * ax, q * ay, q * og, if (i == n) 1f else .32f)
            if (i == n) blaulicht(c, t, raus, q * ax, q * ay, q * og)
        }
        bild(c, trauben, x, y, q * V(0f, 0f, vorn))
    }

    /**
     * Blaulichter auf dem Dach und zwei Frontblitzer im Kühlergrill, solange das Auto vorn ist (Alex 22.12.2026).
     * Über Kreuz im Wechsel, zusammen höchstens 3 Blitze je Sekunde (Rücksicht auf lichtempfindliche Menschen).
     * Die Frontblitzer gehören nicht zum Logo und verschwinden mit dem Zurückfahren.
     */
    private fun blaulicht(c: Canvas, t: Float, raus: Float, x: V, y: V, o: V) {
        for (l in LICHTER) {
            val p = blitz(t, l.start)
            val sichtbar = if (l.front) min(1f, raus * 2) else 0f
            if (p <= 0f && sichtbar <= 0f) continue
            c.save()
            c.concat(perspektive(x, y, o, mx, my))
            stift.shader = null
            for (feld in l.felder) {
                weg.rewind()
                for (i in feld.indices step 2) if (i == 0) weg.moveTo(logoX(feld[0]), logoY(feld[1])) else weg.lineTo(logoX(feld[i]), logoY(feld[i + 1]))
                weg.close()
                if (sichtbar > 0f) { stift.color = Color.argb((255 * sichtbar).toInt(), 20, 120, 225); c.drawPath(weg, stift) }
                if (p > 0f) { stift.color = Color.argb((235 * p).toInt(), 214, 240, 255); c.drawPath(weg, stift) }
            }
            if (p > 0f) {
                c.translate(logoX(l.x), logoY(l.y))
                c.scale(l.radius * e, l.radius * e)
                scheinStift.alpha = (255 * p).toInt()
                c.drawCircle(0f, 0f, 1f, scheinStift)
            }
            c.restore()
        }
    }

    private fun blitz(t: Float, start: Float): Float {
        for (n in 0 until 2) {
            val d = t - (start + .68f * n)
            if (d >= 0f && d < .28f) return min(1f, d / .03f) * (1 - d / .28f).pow(.8f)
        }
        return 0f
    }

    /** Punkt der Logo-Vorlage (1254 px, Mitte 627/623) in Münzkoordinaten. */
    private fun logoX(x: Float) = (x - 627) * r / 568f
    private fun logoY(y: Float) = (y - 623) * r / 568f

    // ---------------------------------------------------------------- Schriftzug

    private fun schriftzug(c: Canvas, t: Float, name: String) {
        val teile = name.ifBlank { "Feuerwehrverein Großjena e.V." }.trim().split(" ", limit = 2)
        val dreh = schriftDrehung(-14 * (1 - weich(teil(t, 3.3f, 4.45f))))
        val my2 = my + r + 74 * e
        val buchstaben = ArrayList<Buchstabe>()
        var nr = 0
        val breiten = FloatArray(2)
        teile.forEachIndexed { zeile, text ->
            val p = if (zeile == 0) fett else halbfett
            p.textSize = (if (zeile == 0) 31f else 25f) * e
            var sperrung = (if (zeile == 0) 1f else 1.2f) * e
            fun summe() = text.sumOf { (p.measureText(it.toString()) + sperrung).toDouble() }.toFloat() - sperrung
            // Lange Namen verkleinern statt umbrechen
            val platz = min(2 * r, mx * 1.84f)
            if (summe() > platz) { val f = platz / summe(); p.textSize *= f; sperrung *= f }
            val gesamt = summe()
            breiten[zeile] = gesamt
            var x = -gesamt / 2
            for (z in text) {
                val b = p.measureText(z.toString()) + sperrung
                val u = teil(t, SCHRIFT + nr * .018f, SCHRIFT + nr * .018f + .45f)
                if (z != ' ' && u > 0) buchstaben += Buchstabe(z.toString(), p, x, b, ((if (zeile == 0) 58 else 93) - 74) * e, u)
                x += b; nr++
            }
        }
        val linie = if (teile.size == 2) weich(teil(t, 3.85f, 4.2f)) * (r * .98f - breiten[1] / 2 - 12 * e) else 0f
        val linieX = breiten[1] / 2 + 12 * e
        val linieY = 19 * e - halbfett.textSize * .34f

        fun lage(b: Buchstabe, z: Float): Matrix {
            val schwung = 1 + 2.4f * (b.u - 1).pow(3) + 1.4f * (b.u - 1).pow(2)
            val w = Math.toRadians(75.0 * (1 - schwung)).toFloat()
            val ort = V(b.x + b.breite / 2, b.y, -520 * e * (1 - b.u).pow(3)) + V(0f, -sin(w), cos(w)) * z
            return perspektive(dreh * V(1f, 0f, 0f), dreh * V(0f, cos(w), sin(w)), dreh * ort, mx, my2)
        }
        fun alles(z: Float, farbe: Int, schatten: Boolean, vorderseite: Boolean) {
            for (b in buchstaben) {
                c.save(); c.concat(lage(b, z))
                val p = b.stift
                val deck = min(1f, b.u * 3.5f)
                if (vorderseite) {
                    p.color = Color.WHITE
                    p.shader = verlauf(p.textSize, glanzAuf(t, b.x + b.breite / 2))
                } else { p.shader = null; p.color = farbe }
                p.alpha = (255 * deck).toInt()
                if (schatten) p.setShadowLayer(8 * e, 3 * e, 9 * e, Color.argb((130 * deck).toInt(), 50, 0, 0)) else p.clearShadowLayer()
                c.drawText(b.text, -b.breite / 2, 0f, p)
                c.restore()
            }
            if (linie > 0) for (v in intArrayOf(-1, 1)) {
                c.save(); c.concat(perspektive(dreh * V(1f, 0f, 0f), dreh * V(0f, 1f, 0f), dreh * V(v * linieX, linieY, z), mx, my2))
                stift.shader = null; stift.color = if (vorderseite) Color.rgb(222, 226, 233) else farbe
                c.drawRect(if (v > 0) 0f else -linie, -1.3f * e, if (v > 0) linie else 0f, 1.3f * e, stift)
                c.restore()
            }
        }
        for (i in 0 until TIEFE_EBENEN) {
            val u = i / (TIEFE_EBENEN - 1f)
            val farbe = Color.rgb(misch(84f, 140f, u).toInt(), misch(8f, 22f, u).toInt(), misch(10f, 24f, u).toInt())
            alles(-TIEFE * e * (1 - i.toFloat() / TIEFE_EBENEN), farbe, schatten = i == 0, vorderseite = false)
        }
        alles(0f, 0, schatten = false, vorderseite = true)
    }

    /** 0…1: wie stark der Glanz gerade auf dieser Stelle des Schriftzugs liegt. */
    private fun glanzAuf(t: Float, x: Float): Float {
        if (t <= 4f || t >= 4.7f) return 0f
        return max(0f, 1 - abs(x - misch(-1.5f * r, 1.6f * r, teil(t, 4f, 4.7f))) / (38 * e))
    }

    private val verlaeufe = HashMap<Pair<Float, Int>, Shader>()
    private fun verlauf(hoehe: Float, glanz: Float): Shader {
        val stufe = (glanz * 8).toInt()
        return verlaeufe.getOrPut(hoehe to stufe) {
            val g = stufe / 8f
            LinearGradient(
                0f, -hoehe * .62f, 0f, 0f, Color.WHITE,
                Color.rgb(misch(205f, 255f, g).toInt(), misch(211f, 255f, g).toInt(), misch(220f, 255f, g).toInt()), Shader.TileMode.CLAMP,
            )
        }
    }

    // ---------------------------------------------------------------- Hilfen

    private fun bild(c: Canvas, b: Ebene, x: V, y: V, o: V, hell: Float = 1f, deckung: Float = 1f, dx: Float = 0f, dy: Float = 0f) {
        c.save(); c.concat(perspektive(x, y, o, mx, my)); flach(c, b, hell, deckung, dx, dy); c.restore()
    }

    private fun flach(c: Canvas, b: Ebene, hell: Float, deckung: Float, dx: Float, dy: Float) {
        // 1024 Bildpunkte entsprechen 1152 Punkten der Logo-Vorlage, darin hat die Münze den Radius 568
        val k = r / 568f * 1152f / 1024f
        ziel.set((b.links - 512) * k + dx, (b.oben - 512) * k + dy, (b.rechts - 512) * k + dx, (b.unten - 512) * k + dy)
        bildStift.alpha = (255 * deckung).toInt()
        bildStift.colorFilter = if (hell < 1f) {
            val v = (255 * hell).toInt()
            LightingColorFilter(Color.rgb(v, v, min(255, (v * 1.08f).toInt())), 0)
        } else null
        c.drawBitmap(b.bild, null, ziel, bildStift)
    }

    /** Matrix für eine Ebene im Raum: [x]/[y] sind ihre Achsen, [o] ihr Ursprung; Fluchtpunkt bei ([px], [py]). */
    private fun perspektive(x: V, y: V, o: V, px: Float, py: Float): Matrix {
        val f = flucht
        werte[0] = x.x - px * x.z / f; werte[1] = y.x - px * y.z / f; werte[2] = o.x + px * (f - o.z) / f
        werte[3] = x.y - py * x.z / f; werte[4] = y.y - py * y.z / f; werte[5] = o.y + py * (f - o.z) / f
        werte[6] = -x.z / f; werte[7] = -y.z / f; werte[8] = (f - o.z) / f
        matrix.setValues(werte)
        return matrix
    }

    private fun muenzDrehung(gradY: Float, gradX: Float, s: Float): Drehung {
        val a = Math.toRadians(gradY.toDouble()); val b = Math.toRadians(gradX.toDouble())
        val ca = cos(a).toFloat(); val sa = sin(a).toFloat(); val cb = cos(b).toFloat(); val sb = sin(b).toFloat()
        return Drehung(V(ca * s, 0f, sa * s), V(sb * sa * s, cb * s, -sb * ca * s), V(-cb * sa * s, sb * s, cb * ca * s))
    }

    private fun schriftDrehung(gradY: Float) = muenzDrehung(gradY, 20f, 1f)

    private fun autoRaus(t: Float): Float {
        val u = teil(t, 1.72f, 2.3f)
        return max(0f, 1 + 2.1f * (u - 1).pow(3) + 1.1f * (u - 1).pow(2)) * (1 - weich(teil(t, 2.7f, 3.25f)))
    }

    private fun teil(t: Float, von: Float, bis: Float) = ((t - von) / (bis - von)).coerceIn(0f, 1f)
    private fun weich(u: Float) = u * u * (3 - 2 * u)
    private fun misch(a: Float, b: Float, u: Float) = a + (b - a) * u

    private fun ebene(c: Context, @DrawableRes id: Int, links: Float = 0f, oben: Float = 0f, rechts: Float = 1024f, unten: Float = 1024f): Ebene {
        val b = BitmapFactory.decodeResource(c.resources, id, BitmapFactory.Options().apply { inScaled = false })
        b.setHasMipMap(true) // kein Flimmern, solange die Münze noch klein ist
        return Ebene(b, links, oben, rechts, unten)
    }

    private fun schrift(c: Context, id: Int) = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = runCatching { c.resources.getFont(id) }.getOrDefault(Typeface.DEFAULT_BOLD)
    }

    companion object {
        /** Gesamtdauer in Sekunden. */
        const val DAUER = 5f
        val ROT = 0xFFC62828.toInt()
        private const val LANDUNG = 1.7f
        private const val SCHRIFT = 3.27f
        private const val DICKE = 15f
        private const val RELIEF = 7f
        private const val TIEFE = 7f
        private const val TIEFE_EBENEN = 7
        private const val RAND = 72
        private val LICHTER = listOf(
            Licht(1.96f, 790f, 548f, 36f, listOf(
                floatArrayOf(758.8f, 538.3f, 773.3f, 537.5f, 774.6f, 559.2f, 752.5f, 562.5f),
                floatArrayOf(778.3f, 538.3f, 817.1f, 537.5f, 825.4f, 559.6f, 780.8f, 557.1f),
            )),
            Licht(2.3f, 953f, 577f, 30f, listOf(floatArrayOf(935.0f, 566.7f, 965.8f, 575.0f, 972.5f, 590.4f, 940.0f, 581.2f))),
            Licht(2.3f, 866f, 792f, 22f, listOf(floatArrayOf(856.7f, 787.5f, 875.0f, 788.3f, 875.8f, 797.1f, 857.5f, 796.2f)), front = true),
            Licht(1.96f, 973f, 798f, 22f, listOf(floatArrayOf(963.8f, 792.5f, 981.2f, 793.8f, 981.2f, 802.5f, 963.8f, 801.2f)), front = true),
        )
        private val SCHATTEN = listOf(.6f to 1f, .35f to .45f)
    }
}
