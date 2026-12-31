package dev.tuckcue.ocrbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.googlecode.tesseract.android.TessBaseAPI
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.text.Normalizer

/**
 * Compares OCR engines on rendered synthetic text. Rendered text is far cleaner than a photo, so
 * these error rates are a lower bound, useful for ranking engines and finding script gaps.
 */
@RunWith(AndroidJUnit4::class)
class OcrBenchmarkTest {
    private data class Sample(val label: String, val lines: List<String>, val size: Float = 44f, val grey: Int = 0)

    private fun samples(lines: List<Pair<String, String>>): List<Sample> {
        // Ten distinct contents, then size and contrast variants of three of them.
        val base = lines.map { (label, text) -> Sample(label, text.split('|')) }
        return base + listOf(
            base[0].copy(label = "small", size = 26f),
            base[1].copy(label = "large", size = 68f),
            base[2].copy(label = "lowContrast", grey = 175),
        )
    }

    private val english = samples(
        listOf(
            "date" to "Exam on 12 January 2027 at 9:30 AM",
            "currency" to "Registration fee ₹2,500 and USD 40.50",
            "deadline" to "Submit the application before Friday",
            "task" to "Buy a notebook tomorrow|Call the library about renewal",
            "timetable" to "Monday Physics 10:00|Tuesday Chemistry 11:30|Friday Mathematics 09:00",
            "receipt" to "SYNTHETIC STORE|Notebook 2 x 45.00 = 90.00|Total 90.00",
            "education" to "Photosynthesis converts light energy into chemical energy",
            "mixedCase" to "Gate B12 boards at 18:45. Seat 14C",
            "symbols" to "Email: demo@example.org Ref #A-7781",
            "paragraph" to "The committee meets on the first Monday|of every month to review open requests",
        ),
    )
    private val hindi = samples(
        listOf(
            "date" to "परीक्षा १२ जनवरी २०२७ को होगी",
            "currency" to "पंजीकरण शुल्क ₹2,500 है",
            "deadline" to "शुक्रवार से पहले आवेदन जमा करें",
            "task" to "कल एक नोटबुक खरीदें|पुस्तकालय को फोन करें",
            "timetable" to "सोमवार भौतिकी 10:00|मंगलवार रसायन 11:30|शुक्रवार गणित 09:00",
            "receipt" to "नमूना दुकान|कापी 2 x 45 = 90|कुल 90 रुपये",
            "education" to "प्रकाश संश्लेषण से पौधे भोजन बनाते हैं",
            "news" to "नगर निगम की बैठक अगले सप्ताह होगी",
            "conjunct" to "विद्यार्थी क्षमता और ज्ञान बढ़ाते हैं",
            "paragraph" to "समिति हर महीने के पहले सोमवार को|खुले अनुरोधों की समीक्षा करती है",
        ),
    )
    private val bengali = samples(
        listOf(
            "date" to "পরীক্ষা ১২ জানুয়ারি ২০২৭ তারিখে হবে",
            "currency" to "নিবন্ধন ফি ৫০০ টাকা",
            "deadline" to "শুক্রবারের আগে আবেদন জমা দিন",
            "task" to "আগামীকাল একটি খাতা কিনুন|গ্রন্থাগারে ফোন করুন",
            "timetable" to "সোমবার পদার্থবিজ্ঞান 10:00|মঙ্গলবার রসায়ন 11:30|শুক্রবার গণিত 09:00",
            "receipt" to "নমুনা দোকান|খাতা 2 x 45 = 90|মোট 90 টাকা",
            "education" to "সালোকসংশ্লেষণে গাছ খাদ্য তৈরি করে",
            "news" to "আগামী সপ্তাহে পৌরসভার সভা হবে",
            "conjunct" to "শিক্ষার্থীরা জ্ঞান ও দক্ষতা অর্জন করে",
            "paragraph" to "কমিটি প্রতি মাসের প্রথম সোমবার|খোলা অনুরোধগুলো পর্যালোচনা করে",
        ),
    )
    private val mixed = samples(
        listOf(
            "enHi" to "Submit form आज ही before 5 PM",
            "enBn" to "Library card নবায়ন due 2027-01-05",
            "hiEn" to "फीस ₹850 pay by Friday",
            "bnEn" to "মোট 450 টাকা paid by UPI",
            "trip" to "Ticket टिकट Platform 4",
            "study" to "Physics भौतिकी পদার্থবিজ্ঞান",
            "shop" to "Rice চাল 5 kg ৳400",
            "note" to "Meeting कल 10:30 Room 12",
            "title" to "Exam পরীক্ষা Time 2 PM",
            "list" to "Milk दूध|Eggs ডিম|Bread 2",
        ),
    )

    private fun render(sample: Sample): Bitmap {
        val height = (sample.lines.size * sample.size * 2 + 80).toInt()
        val bitmap = Bitmap.createBitmap(1400, height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sample.size
            color = Color.rgb(sample.grey, sample.grey, sample.grey)
        }
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            sample.lines.forEachIndexed { i, line -> drawText(line, 30f, 40f + sample.size + i * sample.size * 2, paint) }
        }
        return bitmap
    }

    private fun clean(text: String) = Normalizer.normalize(text, Normalizer.Form.NFC).replace(Regex("\\s+"), " ").trim()

    private fun editDistance(a: String, b: String): Int {
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            for (j in 1..b.length) {
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            previous = current
        }
        return previous[b.length]
    }

    /** Returns the character error rate. */
    private fun measure(engine: String, script: String, set: List<Sample>, recognize: (Bitmap) -> String): Float {
        var errors = 0
        var characters = 0
        var peakPssKb = 0
        val cpuStart = Process.getElapsedCpuTime()
        val times = set.map { sample ->
            val bitmap = render(sample)
            val start = SystemClock.elapsedRealtime()
            val actual = clean(recognize(bitmap))
            val elapsed = SystemClock.elapsedRealtime() - start
            val expected = clean(sample.lines.joinToString(" "))
            val distance = editDistance(expected, actual).coerceAtMost(expected.length)
            errors += distance
            characters += expected.length
            peakPssKb = maxOf(peakPssKb, Debug.MemoryInfo().also(Debug::getMemoryInfo).totalPss)
            Log.i(TAG, "OCRSAMPLE $engine $script ${sample.label} cer=%.3f ms=$elapsed text=$actual".format(distance.toFloat() / expected.length))
            bitmap.recycle()
            elapsed
        }.sorted()
        Log.i(
            TAG,
            "OCRBENCH engine=$engine script=$script samples=${set.size} cer=%.3f ".format(errors.toFloat() / characters) +
                "medianMs=${times[times.size / 2]} maxMs=${times.last()} cpuMs=${Process.getElapsedCpuTime() - cpuStart} peakPssMb=${peakPssKb / 1024}",
        )
        return errors.toFloat() / characters
    }

    private fun tesseract(languages: String, script: String, set: List<Sample>): Float {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.filesDir, "bench")
        File(root, "tessdata").mkdirs()
        for (language in languages.split('+')) {
            val target = File(root, "tessdata/$language.traineddata")
            context.assets.open("tessdata/$language.traineddata").use { input -> target.outputStream().use { input.copyTo(it) } }
        }
        val api = TessBaseAPI()
        assertTrue(api.init(root.absolutePath, languages))
        return try {
            measure("tesseract[$languages]", script, set) { api.setImage(it); api.utF8Text.orEmpty() }
        } finally {
            api.recycle()
        }
    }

    @Test
    fun compareEngines() {
        Log.i(TAG, "OCRBENCH device=${Build.MODEL} api=${Build.VERSION.SDK_INT}")
        val all = mapOf("english" to english, "hindi" to hindi, "bengali" to bengali, "mixed" to mixed)
        assertTrue(all.values.all { it.size >= 10 })
        tesseract("eng", "english", english)
        tesseract("hin", "hindi", hindi)
        tesseract("ben", "bengali", bengali)
        // A loose ceiling for the shipped engine: it catches a broken setup, not small regressions.
        all.forEach { (script, set) ->
            val cer = tesseract("eng+hin+ben", script, set)
            assertTrue("$script CER $cer", cer < 0.10f)
        }

        // Bundled ML Kit has Latin and Devanagari models; there is no Bengali recognizer.
        val latin = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val devanagari = TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        fun read(bitmap: Bitmap, recognizer: com.google.mlkit.vision.text.TextRecognizer) =
            Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0))).text
        measure("mlkit-latin", "english", english) { read(it, latin) }
        all.forEach { (script, set) -> measure("mlkit-devanagari", script, set) { read(it, devanagari) } }
        latin.close()
        devanagari.close()
    }

    private companion object {
        const val TAG = "TuckCueEvidence"
    }
}
