package dev.tuckcue.app

import dev.tuckcue.app.extract.LocalAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

/**
 * Synthetic lines labelled with what a reader would take from them. The accuracy printed is on these
 * lines only, written alongside the rules; it says nothing about real captures.
 */
class ExtractionFixturesTest {
    /** [date] is the one day the line settles, [amount] in hundredths, [action] whether to suggest a task. */
    private class Line(val text: String, val date: String? = null, val amount: Long? = null, val action: Boolean = false)

    private val lines = listOf(
        Line("Submit the completed form by Friday", "2027-01-01", action = true),
        Line("Amount due 5 January 2027, to be paid online", "2027-01-05", action = true),
        Line("Already paid the exam fee."),
        Line("Electricity bill of Rs 1,240 was paid on 3 Jan 2027", "2027-01-03", 124_000),
        Line("The form has been submitted."),
        Line("Pay Rs 500 before 10 January 2027", "2027-01-10", 50_000, true),
        Line("Salary range Rs 5-10 lakh"),
        Line("Fee ₹ 1 500 at the counter"),
        Line("Friday 3 June 2027 is the convocation", "2027-06-03"),
        Line("Meeting moved to Monday", "2027-01-04"),
        Line("Order number 48213 shipped"),
        Line("Call the bank tomorrow", "2026-12-30", action = true),
        Line("Total ₹2.5 lakh for the course", amount = 25_000_000),
        Line("Room 12 is on floor 5"),
        Line("Passport expires on 2027-03-01", "2027-03-01", action = true),
        Line("Remember to book tickets by 15 Jan 2027", "2027-01-15", action = true),
        Line("The trip was cancelled."),
        Line("Complete the course by 1 March 2027", "2027-03-01", action = true),
        Line("You may collect 2 copies", action = true),
        Line("I have already submitted the report"),
        Line("Renew insurance, premium Rs. 3,450, last date 20/01/2027", "2027-01-20", 345_000, true),
        Line("Your payment of INR 999 was successful", amount = 99_900),
        Line("Discount ends soon"),
        Line("Registration fee paid: ₹800", amount = 80_000),
        Line("Bring the completed worksheet on 7 Jan 2027", "2027-01-07", action = true),
        Line("Fee not paid yet, pay by 9 Jan 2027", "2027-01-09", action = true),

        Line("शुल्क ₹1,500 आज जमा करें", "2026-12-29", 150_000, true),
        Line("आवेदन पहले ही जमा कर दिया है"),
        Line("बिजली का बिल जमा कर दिया गया है"),
        Line("अंतिम तिथि 10/01/2027 है", "2027-01-10", action = true),
        Line("250 रुपये का भुगतान हो गया", amount = 25_000),
        Line("फार्म 15 जनवरी 2027 तक जमा करें", "2027-01-15", action = true),
        Line("किताब खरीदनी है", action = true),
        Line("कल दूध खरीदें", action = true),
        Line("यह दो कमरे का घर है"),
        Line("रिपोर्ट भेज दी गई है"),
        Line("रिपोर्ट भेज दीजिए", action = true),
        Line("बजट 2 लाख रुपये है", amount = 20_000_000),
        Line("फीस जमा हो चुकी है"),
        Line("वेतन 5 से 10 लाख रुपये"),
        Line("फीस जमा नहीं हुई है, आज जमा करें", "2026-12-29", action = true),
        Line("अंतिम तिथि से पहले ही जमा करें", action = true),
        Line("शुक्रवार को बैठक है", "2027-01-01"),

        Line("আগামীকাল ৫০০ টাকা জমা দিন", "2026-12-30", 50_000, true),
        Line("ফি আগেই জমা দিয়েছি"),
        Line("ফর্ম জমা দেওয়া হয়েছে"),
        Line("শেষ তারিখ 12/01/2027", "2027-01-12", action = true),
        Line("বই কিনতে হবে", action = true),
        Line("বিল ৳750 জমা দেওয়া হয়ে গেছে", amount = 75_000),
        Line("রিপোর্টটি পাঠান", action = true),
        Line("রিপোর্ট পাঠানো হয়েছে"),
        Line("বাজেট ২ লাখ টাকা", amount = 20_000_000),
        Line("আজ মিটিং আছে", "2026-12-29"),
        Line("১৫ জানুয়ারি ২০২৭ এর মধ্যে জমা দিন", "2027-01-15", action = true),
        Line("এটি দুই কামরার বাড়ি"),
        Line("টাকা পাঠিয়ে দিন", action = true),
        Line("বেতন ৫-১০ লাখ টাকা"),
        Line("ফি জমা দিন, ৳৩০০", amount = 30_000, action = true),
        Line("সোমবার ক্লাস আছে", "2027-01-04"),
    )

    /** Lines the rules get wrong today: Hindi and Bengali month and weekday names, and two action words. */
    private val knownMisses = setOf(
        // "order" is taken as the verb.
        "action: Order number 48213 shipped",
        // "পাঠিয়ে" is not among the action words; "পাঠান" and "পাঠানো" are.
        "action: টাকা পাঠিয়ে দিন",
        "date: फार्म 15 जनवरी 2027 तक जमा करें",
        "date: शुक्रवार को बैठक है",
        "date: ১৫ জানুয়ারি ২০২৭ এর মধ্যে জমা দিন",
        "date: সোমবার ক্লাস আছে",
    )

    @Test
    fun labelledLines() {
        val misses = mutableSetOf<String>()
        for (line in lines) {
            val found = LocalAnalyzer.analyze(line.text, LocalDate.of(2026, 12, 29))
            if (found.dates.mapNotNull { it.date?.toString() } != listOfNotNull(line.date)) misses += "date: ${line.text}"
            if (found.amounts.map { it.minor } != listOfNotNull(line.amount)) misses += "amount: ${line.text}"
            if (found.actions.isNotEmpty() != line.action) misses += "action: ${line.text}"
        }
        for (kind in listOf("date", "amount", "action")) {
            val right = lines.size - misses.count { it.startsWith("$kind:") }
            println("$kind: $right/${lines.size} lines right")
        }
        misses.sorted().forEach { println("miss $it") }
        assertEquals(knownMisses, misses)
    }
}
