// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.spam

import org.junit.Assert.*
import org.junit.Test

class SpamTextTest {
    private val someone = "+447700900123"; private val greek = "+306900000000"
    private fun spam(from: String, text: String) = assertNotNull(text, SpamText.judge(from, text, false))
    private fun fine(from: String, text: String) = assertNull(text, SpamText.judge(from, text, false))

    @Test fun scamsAreFound() {
        spam(someone, "Royal Mail: your parcel is on hold due to an unpaid customs fee. Pay now: https://royalmail-fee.top/pay")
        spam(someone, "HSBC: your account has been suspended. Verify your details within 24 hours at hsbc-secure-login.com/verify")
        spam("INFO", "Your card was blocked. Confirm at http://bit.ly/3xYz")
        spam(someone, "Congratulations! You have won a £500 gift card. Claim here https://prizes-uk.com/x1")
        spam(someone, "WINNER!! As a valued customer you have been selected to receive a £900 prize. To claim call 09061701461")
        spam(greek, "Συγχαρητήρια, κερδίσατε στην κλήρωση! Στείλτε ΝΑΙ στο 54321")
        spam(someone, "50 free spins waiting at best-casino-ever.com")
        spam(someone, "Hi, we offer a part-time remote job, earn up to $300 per day. Message me on WhatsApp +1 555 0100")
        spam(someone, "Hi Mum, I dropped my phone in the sink, this is my new number. Text me back x")
        spam(greek, "ΕΛΤΑ: Το δέμα σας κρατείται λόγω ανεπαρκούς διεύθυνσης. Επιβεβαιώστε εδώ: https://elta-gr.icu/a")
        spam(greek, "ΑΑΔΕ: Έχετε επιστροφή φόρου 235€. Επαληθεύστε την κάρτα σας: https://bit.ly/3abc")
        spam("Bank", "Ο λογαριασμός σας έχει ανασταλεί. Επιβεβαιώστε τα στοιχεία σας http://alpha-gr.xyz")
        spam(greek, "Μαμά έσπασε το κινητό μου, αυτός είναι ο νέος μου αριθμός, στείλε μου")
        spam(greek, "Εργασία από το σπίτι, κερδίστε 200€ την ημέρα! Γράψτε μου στο Telegram")
    }

    @Test fun lettersThatOnlyLookLikeOthersDoNotHideTheWords() =
        spam(someone, "Your p\u200bárcel is on hold. Pay the customs fee: http://bit.ly/zz")

    @Test fun whatPeopleAndServicesReallySendStays() {
        fine("GOOGLE", "G-482913 is your Google verification code.")
        fine(someone, "482913 is your code to sign in to your bank account. Do not share it. https://bank.example.org")
        fine("AlphaBank", "Αγορά 25,40€ με την κάρτα σας *1234 στις 28/12. Αν δεν την κάνατε καλέστε 210 3260000")
        fine("Eurobank", "Ο κωδικός μιας χρήσης είναι 883120 για πληρωμή 45,00€. Μην τον δώσετε σε κανέναν.")
        fine("ACS", "Το δέμα σας 1234567890 παραδίδεται σήμερα 12:00-15:00. Παρακολούθηση: https://www.acscourier.net/track")
        fine("DPD", "Your parcel will be delivered today between 10:12 and 11:12. Track it at https://track.dpd.co.uk/parcels/1")
        fine(someone, "Hi, it's the courier, your parcel is with your neighbour at number 12")
        fine("Cosmote", "Ο λογαριασμός σας 23,50€ λήγει στις 5/1. Πληρώστε στο my.cosmote.gr")
        fine("BOX", "ΔΩΡΟ 10€ ΣΤΟ BOX ΓΙΑ Ο,ΤΙ ΤΡΑΒΑΕΙ Η ΟΡΕΞΗ ΣΟΥ ΑΠΟ 17.000 ΚΑΤΑΣΤΗΜΑΤΑ")
        fine(greek, "ΕΙΧΑΤΕ 1 ΚΛΗΣΗ: +306900000001")
        fine(greek, "Μαμά θα αργήσω, πάρε με τηλέφωνο")
        fine(someone, "Mum lost her phone again, can you call her?")
        fine(someone, "Dinner at 8? Here is the place https://goo.gl/maps/abc")
        fine(someone, "Look at this flat, what do you think? https://www.example.org/flats/12")
        fine(someone, "Can you send me the money for the card? My bank account is the same as before")
        fine(someone, "We won the match! Call me on 6900000000 when you can")
        fine(greek, "Ποιος κέρδισε τελικά; Πάρε με")
        fine("Dentist", "Please confirm your appointment tomorrow at 10:00 by replying YES")
        fine(someone, "I found a part-time job at the bakery, my first pay is on Friday!")
        fine("GOV.UK", "Your prescription is ready to collect")
        fine("112", "Civil Protection: extremely dangerous fire. Leave now towards Marathon")
        fine(someone, ""); fine("", "ok")
    }

    @Test fun aListedSiteIsEnough() = assertEquals(SpamText.Why.SITE, SpamText.judge("Bank", "look http://a.example", true))

    @Test fun theSitesOfAText() {
        assertEquals(listOf("a.example.com", "b.example"), SpamText.sites("See https://A.example.com/x?y=1, and b.example/z. report.pdf 12.30 e.g. 3.50"))
        assertEquals(listOf("evil.example"), SpamText.sites("http://bank.example@evil.example/"))
        assertTrue(SpamText.sites("No link at 10.30, thanks.See you").size <= 1)
    }

    @Test fun theSameAgainFromAnotherNumber() {
        val a = SpamText.print("Black Friday offers at Stathis Shoes, up to seventy percent off every pair until Sunday https://x.example/1")
        assertTrue(SpamText.alike(a, SpamText.print("BLACK FRIDAY offers at Stathis Shoes: up to seventy percent off every pair until Monday https://y.example/2")))
        assertFalse(SpamText.alike(a, SpamText.print("Your shoes are ready to collect at Stathis Shoes until Sunday")))
        assertFalse(SpamText.alike(SpamText.print("see you there"), SpamText.print("see you there")))
    }

    @Test fun aLongTextTakesNoTime() {
        val t = "a.".repeat(4000) + " pay the " + "κ".repeat(4000); val at = System.nanoTime()
        SpamText.judge(someone, t, false); assertTrue((System.nanoTime() - at) / 1_000_000 < 2000)
    }

    private val scam = "Your parcel is on hold, pay the customs fee: http://bit.ly/zz"
    private fun hold(from: SpamText.Sender, text: String, known: Boolean = false, earlier: Boolean = false, listed: Boolean = false, alike: Boolean = false) =
        SpamText.hold(from, text, { known }, { earlier }, { listed }, { alike })

    @Test fun peopleTheUserKnowsAreNeverHeld() {
        assertNotNull(hold(SpamText.Sender(someone), scam))
        assertNull(hold(SpamText.Sender(someone), scam, known = true, listed = true, alike = true))
        assertNull(hold(SpamText.Sender(someone, fine = true), scam))
        assertNull(hold(SpamText.Sender(someone, on = false), scam))
    }

    @Test fun aScamUnderABanksNameDoesNotTakeTheBanksTextsAway() {
        assertNull(hold(SpamText.Sender("Eurobank"), scam, earlier = true))
        val held = SpamText.Sender("Eurobank", held = SpamText.Why.LINK)
        assertNotNull(hold(held, scam))
        assertNull(hold(held, "Αγορά 25,40€ με την κάρτα σας *1234 στις 28/12"))
    }

    @Test fun aHeldNumberStaysButItsCodesComeOut() {
        val held = SpamText.Sender(someone, held = SpamText.Why.WORDS)
        assertNotNull(hold(held, "Hello? Are you there?"))
        assertNull(hold(held, "482913 is your code"))
        assertNotNull(hold(SpamText.Sender(someone, marked = true), "482913 is your code"))
    }

    @Test fun whatTheUserMarkedAndTheListsCount() {
        val t = "Our new collection is here, see it at https://shoes.example.org"
        assertNull(hold(SpamText.Sender("SHOES"), t))
        assertEquals(SpamText.Why.LIKE_MARKED, hold(SpamText.Sender("SHOES"), t, alike = true))
        assertEquals(SpamText.Why.SITE, hold(SpamText.Sender("SHOES"), t, listed = true))
    }

    @Test fun nobodyIsAskedAboutAPersonsLinks() {
        SpamText.hold(SpamText.Sender(someone), "look https://a.example", { true }, { fail(); false }, { fail(); false }, { fail(); false })
    }
}
