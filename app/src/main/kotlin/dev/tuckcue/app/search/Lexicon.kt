package dev.tuckcue.app.search

import java.text.Normalizer

/**
 * Everyday English, Hindi and Bengali vocabulary for finding things said in other words. Hand written from
 * general use, not from any one library; no model and no download. A word or phrase ("|" separates them)
 * is looked up in its singular form.
 */
object Lexicon {
    // Declared first: the tables below are built with it.
    private val SEPARATORS = Regex("[-/\\s]+")

    /**
     * Composed as the index is, lower case, no Devanagari dot, hyphens and slashes as spaces. Called for every
     * word of the tables and every title ranked, so it compiles nothing.
     */
    fun fold(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase().replace("\u093C", "").replace(SEPARATORS, " ").trim()

    /**
     * Short Indic words that begin an unrelated one (फूल and फूलगोभी, "cauliflower"), so a row's word matches whole.
     */
    val WHOLE: Set<String> = (
        "फूल ফুল बाल চুল गाय काम पाठ पता पत्र लेख बर्फ চাল ভাত খাট सेब योग जिम সোনা দোল मेज कब्ज दस्त खाद पेड सिम সিম " +
            "বোনা पार्क পার্ক লিক बीज বীজ দাবা ছাড়"
        ).split(' ').map(::fold).toSet()

    /** Each line says one thing several ways: translations, synonyms, abbreviations and other names. */
    private val SAME = """
        mother|mum|mom|mummy|maa|amma|माँ|मां|मम्मी|মা
        father|dad|daddy|papa|baba|पिता|पापा|বাবা
        wife|patni|biwi|पत्नी|স্ত্রী|বউ
        husband|pati|पति|স্বামী
        son|बेटा|ছেলে
        daughter|beti|बेटी|মেয়ে
        child|children|kid|bachcha|bacche|बच्चा|बच्चे|বাচ্চা
        brother|bhai|भाई|ভাই|দাদা
        sister|behen|didi|बहन|বোন|দিদি
        grandmother|grandma|granny|dadi|nani|dida|thakurma|दादी|नानी|দিদা|ঠাকুমা
        grandfather|grandpa|dadu|दादा|नाना|দাদু

        birthday|bday|janamdin|janmadin|janmdin|जन्मदिन|জন্মদিন
        wedding|marriage|shaadi|shadi|vivah|biye|शादी|विवाह|বিয়ে|বিবাহ
        anniversary|wedding anniversary|marriage anniversary|saalgirah|salgirah|barshiki|bibaho barshiki|सालगिरह|वर्षगांठ|বিবাহবার্ষিকী|বার্ষিকী
        gift|uphaar|तोहफा|उपहार|উপহার
        festival|tyohar|utsav|त्योहार|उत्सव|উৎসব

        money|paisa|paise|पैसा|पैसे|টাকা|পয়সা
        salary|wage|payslip|वेतन|বেতন
        loan|कर्ज|ऋण|লোন|ঋণ
        emi|instalment|installment|equated monthly instalment|किस्त|কিস্তি
        bill|invoice|बिल|বিল
        tax|टैक्स|ট্যাক্স
        insurance|bima|बीमा|বীমা|বিমা
        bank|बैंक|ব্যাংক
        account|खाता|অ্যাকাউন্ট
        price|cost|daam|kimat|कीमत|दाम|দাম
        expense|expenditure|spending|kharcha|खर्च|খরচ
        refund|reimbursement
        deposit|advance|security deposit

        doctor|dr|physician|डॉक्टर|डाक्टर|ডাক্তার
        medicine|medication|meds|dawa|dawai|davai|दवा|दवाई|दवाइयाँ|दवाइयां|ওষুধ
        hospital|clinic|nursing home|अस्पताल|হাসপাতাল
        appointment|consultation|visit|checkup|check up
        vaccine|vaccination|booster|injection|टीका|টিকা
        fever|bukhar|बुखार|জ্বর
        sleep|sleeping|neend|नींद|ঘুম
        exercise|workout|vyayam|व्यायाम|ব্যায়াম
        dentist|dental|दांत|দাঁত
        spectacles|eyeglasses|chashma|चश्मा|চশমা
        bp|blood pressure|रक्तचाप|রক্তচাপ
        hb|haemoglobin|hemoglobin
        cbc|complete blood count
        ecg|electrocardiogram
        bmi|body mass index
        sugar level|blood sugar|glucose level

        house|home|ghar|घर|বাড়ি
        flat|apartment|फ्लैट|ফ্ল্যাট
        lease|tenancy|rent agreement|rental agreement
        room|kamra|कमरा|ঘর
        kitchen|rasoi|रसोई|রান্নাঘর
        garden|bagicha|bageecha|बगीचा|বাগান
        plant|paudha|पौधा|पौधे|গাছ|চারা
        fridge|refrigerator|फ्रिज|ফ্রিজ
        washing machine|washer|laundry machine
        ac|air conditioner|air conditioning|एसी|এসি
        tv|television|टीवी|টিভি
        tap|faucet|नल
        repair|repairing|repaired|fix|fixing|fixed|mend|mending|theek karna|ठीक करना|marammat|मरम्मत|মেরামত|সারানো|sarano

        electricity|bijli|बिजली|বিদ্যুৎ|কারেন্ট
        water|paani|pani|पानी|জল|পানি
        gas|lpg|गैस|গ্যাস
        internet|broadband|wifi|wi fi|fibre|fiber|इंटरनेट|वाईफाई|ইন্টারনেট|ওয়াইফাই
        phone|mobile|cellphone|cell phone|smartphone|फोन|मोबाइल|ফোন|মোবাইল
        recharge|topup|top up|रिचार्ज|রিচার্জ
        password|passcode|पासवर्ड|পাসওয়ার্ড

        car|automobile|gaadi|gadi|गाड़ी|कार|গাড়ি
        bike|motorcycle|motorbike|scooter|scooty|बाइक|বাইক
        tyre|tire|टायर|টায়ার
        parking|parked|पार्किंग|পার্কিং
        licence|license|लाइसेंस|লাইসেন্স
        petrol|fuel|diesel|पेट्रोल|পেট্রোল

        train|rail|railway|irctc|ट्रेन|रेल|ট্রেন|রেল
        flight|airline|plane|aeroplane|airplane|फ्लाइट|उड़ान|ফ্লাইট|বিমান
        ticket|टिकट|টিকিট
        booking|reservation|reserve|reserved|pnr|बुकिंग|বুকিং
        hotel|accommodation|homestay|lodge|होटल|হোটেল
        trip|travel|tour|journey|vacation|holiday|yatra|यात्रा|ভ্রমণ
        passport|पासपोर्ट|পাসপোর্ট
        visa|वीज़ा|वीजा|ভিসা
        bus|बस|বাস
        luggage|baggage

        school|स्कूल|विद्यालय|স্কুল|বিদ্যালয়
        college|कॉलेज|महाविद्यालय|কলেজ
        exam|examination|परीक्षा|পরীক্ষা
        routine|timetable|time table|रूटीन|रुटीन|রুটিন|সময়সূচী
        class|lesson|कक्षा|क्लास|ক্লাস
        form|फॉर्म|फ़ॉर्म|ফর্ম
        certificate|प्रमाणपत्र|সার্টিফিকেট
        submit|deposit karna|jama|जमा|জমা

        job|naukri|नौकरी|চাকরি
        office|daftar|दफ्तर|ऑफिस|অফিস
        interview|इंटरव्यू|साक्षात्कार|ইন্টারভিউ
        resume|cv|curriculum vitae|biodata|बायोडाटा|বায়োডাটা

        document|paperwork|doc|दस्तावेज|দলিল|নথি
        card|कार्ड|কার্ড
        photo|picture|photograph|फोटो|तस्वीर|ছবি
        manual|instruction|user guide
        warranty|guarantee|वारंटी|गारंटी|ওয়ারেন্টি|গ্যারান্টি
        template|sample|format
        list|suchi|सूची|ফর্দ|তালিকা

        film|movie|cinema|फिल्म|मूवी|সিনেমা|চলচ্চিত্র
        book|kitab|kitaab|किताब|पुस्तक|বই
        song|gana|gaana|गाना|गीत|গান
        music|sangeet|संगीत|সঙ্গীত
        story|tale|kahani|कहानी|कथा|golpo|গল্প|kahini|কাহিনী
        poem|poetry|kavita|kobita|कविता|কবিতা
        rain|barish|baarish|brishti|बारिश|বৃষ্টি

        mango|आम|আম
        aam|आम|আম
        pickle|achar|achaar|अचार|আচার
        mustard|sarson|shorshe|sorshe|सरसों|সর্ষে|সরষে
        mustard oil|sarson ka tel|sarson tel|shorsher tel|सरसों का तेल|सरसों तेल|সর্ষের তেল|সরষের তেল|সর্ষে তেল
        oil|तेल|তেল
        fish|machli|machhli|maach|मछली|মাছ
        chicken|murgi|murga|मुर्गी|मुर्गा|চিকেন|মুরগি
        mutton|meat|gosht|मांस|गोश्त|মাংস
        vegetable|veggies|sabzi|sabji|सब्जी|सब्ज़ी|সবজি
        fruit|phal|फल|ফল
        banana|kela|केला|কলা
        coconut|nariyal|narkel|narikel|नारियल|নারকেল|নারিকেল
        jaggery|gur|gud|gurh|गुड़|গুড়
        naru|नारू|নাড়ু
        momo|momos|मोमो|মোমো
        sugar|chini|cheeni|चीनी|চিনি
        salt|namak|नमक|লবণ|নুন
        flour|atta|maida|आटा|मैदा|আটা|ময়দা
        lentil|daal|दाल|ডাল
        dal|daal|दाल|ডাল
        curd|yogurt|yoghurt|dahi|दही|দই
        doi|दही|দই
        tea|chai|cha|चाय|চা
        coffee|कॉफी|कॉफ़ी|কফি
        sweet|mithai|mishti|मिठाई|মিষ্টি
        garlic|lahsun|lehsun|roshun|लहसुन|রসুন
        ginger|adrak|अदरक|আদা
        chilli|chili|chile|mirch|mirchi|मिर्च|লঙ্কা|মরিচ
        brinjal|eggplant|aubergine|baingan|begun|बैंगन|বেগুন
        cauliflower|gobi|gobhi|phoolkopi|गोभी|ফুলকপি
        spinach|palak|पालक|পালং
        grocery|groceries|ration|kirana|किराना|রেশন|মুদি

        dog|puppy|kutta|कुत्ता|कुत्ते|কুকুর
        cat|kitten|बिल्ली|বিড়াল
        billi|बिल्ली|বিড়াল
        pet|paltu|पालतू|পোষা|পোষ্য

        bangalore|bengaluru|blr|बेंगलुरु|বেঙ্গালুরু
        kolkata|calcutta|ccu|कोलकाता|কলকাতা
        mumbai|bombay|मुंबई|মুম্বাই
        chennai|madras|चेन्नई|চেন্নাই
        delhi|new delhi|ndls|दिल्ली|দিল্লি
        hyderabad|hyd|हैदराबाद|হায়দরাবাদ
        gurgaon|gurugram
        mysore|mysuru
        varanasi|banaras|benares|kashi|वाराणसी|বারাণসী
        prayagraj|allahabad
        kochi|cochin
        thiruvananthapuram|trivandrum
        puducherry|pondicherry
        howrah|hwh|হাওড়া
        sealdah|sdah|শিয়ালদহ
        new jalpaiguri|njp|নিউ জলপাইগুড়ি
        usa|america|united states
        uk|britain|england|united kingdom
        japan|japanese
        china|chinese
        india|indian
        france|french
        germany|german
        italy|italian
        thailand|thai
        nepal|nepali
        korea|korean

        itr|income tax return
        gst|goods and services tax
        tds|tax deducted at source
        aadhaar|aadhar|uidai|unique identification authority|आधार|আধার
        kyc|know your customer
        lic|life insurance corporation
        kmc|kolkata municipal corporation
        bmc|brihanmumbai municipal corporation
        mcd|municipal corporation of delhi
        psk|passport seva kendra
        rto|regional transport office
        puc|pollution under control
        upi|unified payments interface
        sip|systematic investment plan
        fd|fixed deposit
        ppf|public provident fund
        epf|pf|provident fund
        nps|national pension system
        otp|one time password
        dob|date of birth
        sbi|state bank of india
    """

    /** A broad word and the narrower ones it should also find. Never the other way round. */
    private val BROADER = """
        fish > mach
        mach > fish, maach, মাছ
        mango > aam
        aam > mango
        lentil > dal
        dal > lentil
        curd|yogurt|yoghurt|dahi > doi
        doi > curd, yogurt, dahi
        cat|kitten > billi
        billi > cat, kitten
        uncle > mama, kaka
        mama|kaka > uncle
        computer > pc
        pc > computer, desktop
        power > electricity, bijli
        pet|animal > dog, puppy, cat, kitten, vet, veterinary, rabies, paws, parrot, aquarium, kennel, leash
        painting|paint|art|artwork|drawing|sketching > brush, easel, canvas, turpentine, palette, acrylic, watercolour, watercolor, sketch, bristle, pigment, emulsion, crayon
        exercise|fitness|workout|training > gym, squat, lunge, push up, pushup, deadlift, dumbbell, barbell, yoga, running, jog, jogging, cardio, stretch, plank, cycling, swimming, strength, sun salutation
        insomnia|sleeplessness > sleep, sleeping, bedtime, melatonin
        gardening|greenery|garden|plant > plant, garden, gardening, seedling, sapling, succulent, tulsi, soil, compost, flower, leaves, terrace, balcony, aphid, neem
        sick|ill|unwell|illness|fever|flu > fever, unwell, sick, ill, flu, cough, infection, vomiting, nausea, weakness
        health|medical > doctor, clinic, hospital, medicine, prescription, vaccine, diagnosis, blood, hospitalisation, hospitalization
        medicine|medication > tablet, capsule, syrup, prescription, dose, dosage, ointment, antibiotic, paracetamol, ibuprofen, metformin, telmisartan, amlodipine, losartan, atorvastatin, thyroxine, pantoprazole, goli, गोली
        space|outer space|astronomy > astronaut, galaxy, wormhole, planet, rocket, orbit, nasa, isro, moon, mars, satellite, spaceship, cosmos, universe, telescope
        ancient|history|historic|historical|antiquity > ancient, museum, mummy, archaeology, archaeological, heritage, antique, ruins, relic, fort, excavation
        artefact|artifact|relic|antique|exhibit > museum, mummy, gallery, exhibit, sculpture, relic
        vehicle > car, bike, scooter, motorcycle, tyre, tire, wheel, engine, brake, clutch, truck, bicycle
        maintenance|upkeep > service, servicing, repair, oil change, replace, changing, puncture, tune up
        finance|financial|investment > money, investing, investment, wealth, savings, budget, mutual fund, stock, share, sip, index fund
        reading|read > book, article, novel
        dish|food|meal|cuisine > recipe, curry, fry, gravy, biryani
        fish|seafood > ilish, hilsa, rohu, katla, pomfret, prawn, shrimp, chingri, salmon, tuna, इलिश, ইলিশ, চিংড়ি, রুই
        meat|non veg > chicken, mutton, lamb, pork, fish, egg
        sweet|dessert > dessert, cake, mithai, ladoo, laddu, gulab jamun, rasgulla, sandesh, payesh, kheer, halwa, pudding, cookie, biscuit, brownie, pastry, chocolate, cocoa, ice cream, jaggery, gur, banana, naru, tiramisu, मिठाई, गुड़, মিষ্টি, গুড়, নাড়ু
        drink|beverage > coffee, tea, juice, lassi, shake, smoothie, sharbat
        breakfast > oats, idli, dosa, poha, upma, paratha
        fruit > mango, banana, apple, orange, papaya, guava, pomegranate
        energy|renewable > solar, electricity, wind, turbine
        green energy|renewable energy|solar power|clean energy > solar, rooftop, renewable, net metering
        environment|environmental|climate|ecology > climate, warming, glacier, pollution, deforestation, drought, flood, emission, carbon, recycling, wildlife
        job hunting|job search|career|placement > interview, resume, cv, vacancy, hiring, recruiter, career
        appliance > fridge, refrigerator, washing machine, microwave, oven, geyser, mixer, grinder, air conditioner
        electronics|gadget|device > laptop, phone, headphones, earphones, kindle, camera, tablet, speaker, charger
        furniture > chair, table, desk, bed, sofa, almirah, wardrobe, shelf
        clothes|clothing|outfit|dress > shirt, saree, sari, kurta, sherwani, jacket, shawl, scarf, jeans, sweater, thermals
        footwear > shoes, sandals, slippers, boots
        jewellery|jewelry > ring, necklace, earring, bangle, gold
        stationery > pen, pencil, notebook, diary
        phone|mobile > recharge, sim, jio, airtel, vodafone, bsnl
        trip|travel|vacation|holiday > packing, itinerary, flight, train, hotel, booking
        flat|apartment > landlord, rent, tenancy
        flight|airline > indigo, vistara, spicejet, akasa, air india, emirates, boarding, departure
        mountain|hill|hill station > himalaya, himalayan, trek, pine, kanchenjunga, valley, snow, darjeeling, ladakh
        beach|sea|coast > beach, sea, island
        programming|coding|software|development > code, coding, kotlin, java, python, developer, algorithm, database, system design
        math|maths|mathematics > trigonometry, algebra, geometry, calculus, arithmetic, statistics
        biology > photosynthesis, genetics, chlorophyll, cell
        physics > motion, inertia, newton, optics, thermodynamics
        chemistry > atom, molecule, acid, reaction
        science > physics, chemistry, biology
        politics|polity|civics|constitution > constitution, rights, parliament, writ, election
        sport > cricket, football, tennis, badminton, hockey, kabaddi, wrestling
        mystery|detective|thriller|crime > mystery, detective, thriller, crime, रहस्य, রহস্য, গোয়েন্দা
        comedy|funny|humour|humor > comedy, funny, meme, joke
        animation|animated|cartoon > animated, animation, anime
        emergency > ambulance, police, fire, security, plumber, electrician
        identity|id proof|id card > aadhaar, passport, pan, voter, licence
        utility|utilities > electricity, water, gas, broadband, recharge
        transport|commute > bus, train, metro, cab, taxi
        cab|taxi > uber, ola, rickshaw
        delivery|parcel|package > order, courier, shipped, arriving, tracking, amazon, flipkart
        groceries|grocery > rice, atta, oil, dal, milk, egg, detergent, vegetable
        cleaning > wash, rinse, detergent, soap, mop, broom
        instrument > guitar, piano, harmonium, tabla, violin, flute, sitar
    """

    /** Words that describe what is wanted more than name it: they rank results but are not required. */
    val LIGHT: Set<String> = (
        "about after again apply ask away back bad been best better call card carry check come cook current date day detail details did " +
            "dish error every extra food get give go going good got help idea ideas info information instructions is know last latest leave level " +
            "like long look looking made make many mean means meant month monthly more most much my need needed needs new next number often " +
            "old outer own paid paper papers part past personal please problem put remedies remedy right sample samples say schedule see set " +
            "should some stuff supplies take tell term terms thing things time tips to today use used using want wanted way week weekly " +
            "which who why work year yearly level remember remind crisis issue issues " +
            "चाहिए करना करनी करने हुआ कैसे कब क्या कितना बनाएं बनाते लिए वाला " +
            "কখন কিভাবে কেমন করতে হবে চাই " +
            "kaise kaisa kab kya kitna kitni karna karni karne kare karein banaye banate banana chahiye niye jonno kothay kobe ki"
        ).split(' ').map(::fold).toSet() - "banana"

    /** Words that only shape a question: never searched for beside other words. */
    val ASKING: Set<String> = (
        "about after again ask did get give go going got is many mean means meant more most much my need needed needs say see should " +
            "some take tell to use using cook make made making want wanted which who why please चाहिए करना करनी करने कैसे कब क्या कितना " +
            "কখন কিভাবে কেমন করতে হবে চাই kaise kaisa kab kya kitna kitni karna karni karne kare karein chahiye kobe ki"
        ).split(' ').map(::fold).toSet()

    private val rows = (listOf(SAME, BROADER) + DOMAIN_TABLES).flatMap { table ->
        table.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith('#') }
    }

    private val same: Map<String, List<String>> = buildMap<String, LinkedHashSet<String>> {
        rows.filter { '>' !in it }.forEach { line ->
            val words = line.split('|').map(::fold)
            words.forEach { getOrPut(it) { LinkedHashSet() }.addAll(words) }
        }
    }.mapValues { it.value.toList() }

    private val narrower: Map<String, List<String>> = buildMap<String, LinkedHashSet<String>> {
        rows.filter { '>' in it }.forEach { line ->
            val (heads, members) = line.split('>')
            heads.split('|').map(::fold).forEach { head -> getOrPut(head) { LinkedHashSet() }.addAll(members.split(',').map(::fold)) }
        }
    }.mapValues { it.value.toList() }

    /** Longest phrase, in words, that [same] or [narrower] can be asked about. */
    const val LONGEST = 4

    /** Other ways of saying [phrase] (already folded), without the phrase itself. */
    fun sameAs(phrase: String): List<String> = same[phrase].orEmpty().filter { it != phrase }

    /** Narrower words for [phrase] (already folded). */
    fun narrowerThan(phrase: String): List<String> = narrower[phrase].orEmpty()

    fun knows(phrase: String) = phrase in same || phrase in narrower

    /** Every word or phrase with an entry. */
    val words: Set<String> get() = same.keys + narrower.keys
}
