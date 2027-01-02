package dev.tuckcue.app.search

/**
 * Vocabulary by everyday domain, read by [Lexicon]. `a|b|c` says one thing several ways and works in every
 * direction. `head|head > a, b` lets a head find narrower words, never the reverse, so a word with a second
 * meaning goes on that side. `#` lines are headings. One string per domain stays under the 64 KB constant limit.
 */
internal val DOMAIN_TABLES: List<String > = listOf(
    """
    # actions
    buy|buying|bought|purchase|purchased|kharidna|khareedna|kharidana|खरीदना|खरीदें|खरीदनी|kena|kinte|kinbo|কেনা|কিনব
    # One way: কিনতে typed by itself stays literal.
    buy|purchase > কিনতে
    sell|selling|sold|bechna|बेचना|বিক্রি|bikri
    pay|paying|paid|payment|chukana|चुकाना|bhugtan|भुगतान|পরিশোধ
    watch|watching|watched|dekhna|dekhni|देखना|देखनी|dekhbo|দেখা|দেখব
    cancel|cancelled|canceled|cancellation|रद्द|বাতিল
    renew|renewal|renewing|नवीनीकरण|নবায়ন|রিনিউ
    register|registration|sign up|signup|enrol|enroll|enrolment|enrollment|पंजीकरण|রেজিস্ট্রেশন|নিবন্ধন
    borrow|borrowed|lend|lent|udhar|udhaar|उधार
    dues|charges|outstanding|bakaya|बकाया|বকেয়া
    pay|payment > settle, settled
    settle|settled|settling|clear|cleared|clearing > pay, paid, payment
    watch > to see, must see
    """,
    """
    # food and cooking
    cook|cooking|cooked|pakana|पकाना|ranna|রান্না|রাঁধা
    bake|baking|baked|बेक|বেক
    fry|frying|fried|talna|तलना|ভাজা|bhaja
    boil|boiled|boiling|ubalna|उबालना|সেদ্ধ
    breakfast|nashta|naashta|नाश्ता|নাশতা|জলখাবার|jolkhabar
    lunch|दोपहर का खाना|দুপুরের খাবার
    dinner|supper|रात का खाना|রাতের খাবার
    snack|tiffin|टिफिन|টিফিন
    restaurant|eatery|dhaba|ढाबा|रेस्तरां|रेस्टोरेंट|রেস্তোরাঁ|রেস্টুরেন্ট
    bread|roti|chapati|chapatti|रोटी|রুটি
    rice|chawal|चावल|ভাত|চাল
    potato|aloo|alu|आलू|আলু
    onion|pyaz|pyaaz|peyaj|प्याज|पयाज|পেঁয়াজ
    tomato|tamatar|टमाटर|টমেটো
    egg|anda|अंडा|ডিম
    soup|shorba|सूप|শোরবা|স্যুপ
    salad|सलाद|সালাদ
    spice|masala|मसाला|মশলা
    ghee|घी|ঘি
    paneer|पनीर|পনির|cottage cheese
    peanut|groundnut|moongphali|मूंगफली|চিনাবাদাম
    cumin|jeera|जीरा|জিরা
    turmeric|haldi|holud|हल्दी|হলুদ
    coriander|cilantro|dhania|dhaniya|धनिया|ধনেপাতা|ধনিয়া
    cooking|recipe > bake, fry, boil, marinate, simmer, knead, saute
    spice > cumin, turmeric, coriander, cardamom, clove, cinnamon, pepper, saffron, jeera, haldi, elaichi, garam masala
    bread > naan, paratha, puri, luchi, toast, bun, sourdough
    snack > samosa, pakora, pakoda, chips, namkeen, chaat, biscuit
    noodles|pasta > spaghetti, macaroni, maggi, ramen, chowmein, penne
    """,
    """
    # groceries
    milk|doodh|dudh|दूध|দুধ
    cheese|चीज़|চিজ
    butter|makhan|मक्खन|মাখন
    wheat|gehun|गेहूं|গম
    gram flour|besan|बेसन|বেসন
    chickpea|chickpeas|chana|chole|चना|छोले|ছোলা
    kidney bean|kidney beans|rajma|राजमा|রাজমা
    pea|peas|matar|मटर|মটরশুঁটি
    cabbage|patta gobi|bandhakopi|पत्ता गोभी|বাঁধাকপি
    carrot|gajar|गाजर|গাজর
    cucumber|kheera|khira|खीरा|শসা
    pumpkin|kaddu|kumro|कद्दू|কুমড়ো
    okra|bhindi|ladies finger|lady finger|भिंडी|ঢেঁড়স
    radish|mooli|muli|मूली|মুলো
    apple|seb|सेब|আপেল
    orange|santra|संतरा|কমলালেবু
    grapes|angoor|अंगूर|আঙুর
    lemon|lime|nimbu|नींबू|লেবু
    soap|sabun|साबुन|সাবান
    detergent|washing powder|डिटर्जेंट|ডিটারজেন্ট
    toothpaste|टूथपेस्ट|টুথপেস্ট
    shopping list|grocery list|kirana list|सामान की सूची|বাজারের ফর্দ
    vegetable > potato, onion, tomato, brinjal, cauliflower, spinach, cabbage, carrot, cucumber, pumpkin, okra, radish, आलू, प्याज, टमाटर, আলু, পেঁয়াজ, বেগুন
    fruit > grapes, lemon, watermelon, pineapple, litchi, lychee, आम, केला, সেব
    dairy > milk, curd, cheese, butter, paneer, ghee, yogurt
    pulses|legumes > lentil, dal, chickpea, chana, rajma, moong, masoor, toor
    toiletries > soap, shampoo, toothpaste, toothbrush, razor, deodorant, conditioner
    staples > rice, wheat, atta, flour, dal, oil, sugar, salt
    """,
    """
    # home and repairs
    leak|leaking|leaked|leakage|seepage|रिसाव|टपक|tapak|লিক
    plumber|प्लंबर|নলের মিস্ত্রি
    electrician|bijli mistri|इलेक्ट्रीशियन|ইলেকট্রিশিয়ান
    carpenter|barhai|बढ़ई|ছুতার|কাঠমিস্ত্রি
    paint job|whitewash|रंगाई|पुताई|রং করা
    pest control|कीट नियंत्रण|পেস্ট কন্ট্রোল
    mosquito|machhar|मच्छर|মশা
    cockroach|तिलचट्टा|कॉकरोच|আরশোলা|তেলাপোকা
    broken|damaged|kharab|खराब|टूटा|ভাঙা|নষ্ট
    install|installation|installed|fitting|लगवाना|বসানো
    maid|domestic help|house help|kaamwali|कामवाली|কাজের লোক|কাজের মাসি
    laundry|dhulai|धुलाई|কাপড় কাচা|ধোলাই
    cleaning|safai|सफाई|পরিষ্কার
    key|keys|chabi|chabhi|चाबी|চাবি
    door|darwaza|दरवाज़ा|दरवाजा|দরজা
    window|khidki|खिड़की|জানালা
    roof|ceiling|छत|ছাদ
    wall|deewar|दीवार|দেয়াল
    bathroom|toilet|washroom|restroom|शौचालय|बाथरूम|বাথরুম|শৌচাগার
    bedroom|शयनकक्ष|শোবার ঘর
    bed|bistar|पलंग|बिस्तर|বিছানা|খাট
    chair|kursi|कुर्सी|চেয়ার
    table|टेबल|টেবিল|mez|मेज़
    fan|pankha|पंखा|পাখা|ফ্যান
    light bulb|bulb|tube light|tubelight|बल्ब|বাল্ব
    geyser|water heater|गीज़र|গিজার
    cylinder|gas cylinder|सिलेंडर|সিলিন্ডার
    rent|kiraya|किराया|ভাড়া|bhara
    landlord|house owner|makan malik|मकान मालिक|বাড়িওয়ালা
    tenant|kirayedar|किरायेदार|ভাড়াটে|ভাড়াটিয়া
    maintenance charge|maintenance fee|society charge|society maintenance
    plumbing > plumber, leak, tap, pipe, drain, flush, sink, clog, blocked
    wiring|electrical > electrician, switch, socket, fuse, mcb, inverter, short circuit
    carpentry|woodwork > carpenter, hinge, drawer, cupboard, plywood
    renovation|home improvement > paint, whitewash, tiles, tiling, carpenter, waterproofing, false ceiling
    pest > mosquito, cockroach, termite, rat, ant, bedbug, pest control
    repair > leak, broken, plumber, electrician, carpenter, mechanic
    utensil|cookware > frying pan, kadai, pot, cooker, pressure cooker, tawa, spoon, ladle, knife
    """,
    """
    # health and medicine
    pain|ache|dard|दर्द|ব্যথা
    headache|head ache|migraine|sir dard|सिरदर्द|सिर दर्द|মাথাব্যথা|মাথা ব্যথা
    stomach ache|stomach pain|pet dard|पेट दर्द|পেট ব্যথা
    toothache|tooth ache|दांत दर्द|দাঁত ব্যথা
    back pain|backache|kamar dard|कमर दर्द|কোমর ব্যথা
    cough|khansi|खांसी|खाँसी|কাশি
    sneeze|sneezing|छींक|হাঁচি
    loose motion|loose motions|diarrhoea|diarrhea|dast|दस्त|ডায়রিয়া
    constipation|kabz|कब्ज़|कब्ज|কোষ্ঠকাঠিন্য
    acidity|heartburn|gastric|एसिडिटी|অম্বল|অ্যাসিডিটি
    allergy|allergic|एलर्जी|অ্যালার্জি
    diabetes|diabetic|madhumeh|मधुमेह|डायबिटीज़|ডায়াবেটিস|sugar disease
    hypertension|high bp|high blood pressure
    thyroid|थायराइड|থাইরয়েড
    injury|wound|chot|चोट|আঘাত|চোট
    fracture|broken bone|फ्रैक्चर|হাড় ভাঙা
    surgery|operation|ऑपरेशन|অপারেশন
    blood test|lab test|pathology|खून की जांच|रक्त जांच|রক্ত পরীক্ষা
    report|test report|रिपोर्ट|রিপোর্ট
    xray|x ray|एक्सरे|এক্সরে
    pharmacy|chemist|medical store|drugstore|medical shop|दवाखाना|ওষুধের দোকান
    eye|eyes|aankh|आंख|आँख|চোখ
    tooth|teeth|daant|दांत|দাঁত
    skin|twacha|त्वचा|ত্বক
    hair|baal|बाल|চুল
    pregnancy|pregnant|गर्भावस्था|গর্ভাবস্থা
    diet|आहार|ডায়েট|পথ্য
    weight|wazan|vajan|वज़न|वजन|ওজন
    mental health|मानसिक स्वास्थ्य|মানসিক স্বাস্থ্য
    stress|anxiety|tension|तनाव|চিন্তা|উদ্বেগ
    periods|menstruation|menstrual|माहवारी|ঋতুস্রাব
    remedy|home remedy|gharelu nuskha|घरेलू नुस्खा|ঘরোয়া টোটকা
    cold > common cold, sardi, jukam, zukam, सर्दी, जुकाम, সর্দি, sneeze, runny nose
    pain > headache, migraine, toothache, backache, cramp, sprain, stomach ache
    specialist > cardiologist, dermatologist, gynaecologist, gynecologist, paediatrician, pediatrician, orthopaedic, orthopedic, neurologist, ophthalmologist, dentist, physiotherapist, psychiatrist
    heart|cardiac > cardiologist, ecg, cholesterol, angioplasty, echocardiogram
    dental > dentist, tooth, teeth, root canal, cavity, braces, filling
    eye care|vision > optician, ophthalmologist, spectacles, glasses, lens, cataract, eye test
    skin care|skincare > sunscreen, moisturiser, moisturizer, face wash, dermatologist, serum
    test|medical test > blood test, xray, mri, ct scan, ultrasound, ecg, cbc
    first aid > bandage, antiseptic, wound, burn, dettol
    """,
    """
    # money, bills, tax and banking
    cash|nakad|नकद|নগদ
    savings|bachat|बचत|সঞ্চয়
    interest|byaj|byaaj|ब्याज|সুদ
    debit card|atm card|डेबिट कार्ड|ডেবিট কার্ড
    credit card|क्रेडिट कार्ड|ক্রেডিট কার্ড
    cheque|checque|चेक|চেক
    passbook|पासबुक|পাসবই
    statement|bank statement|account statement
    transfer|transferred|neft|rtgs|imps|ट्रांसफर|ট্রান্সফার
    receipt|rasid|raseed|roshid|रसीद|রসিদ
    penalty|challan|jurmana|जुर्माना|चालान|জরিমানা
    fine > penalty, challan
    penalty|challan > fine
    discount|छूट|ছাড়
    discount > offer, sale
    offer|sale > discount
    budget|बजट|বাজেট
    profit|munafa|मुनाफा|লাভ
    investment|invest|investing|nivesh|निवेश|বিনিয়োগ
    shares|stocks|share market|stock market|शेयर|শেয়ার
    mutual fund|म्यूचुअल फंड|মিউচুয়াল ফান্ড
    pension|पेंशन|পেনশন
    donation|donate|daan|चंदा|চাঁদা|অনুদান
    subscription|membership fee|सदस्यता|সাবস্ক্রিপশন
    premium|प्रीमियम|প্রিমিয়াম
    claim|insurance claim|क्लेम|ক্লেম
    due date|last date|deadline|अंतिम तिथि|आखिरी तारीख|শেষ তারিখ
    utility bill|utility bills
    utility bill > electricity bill, water bill, gas bill, broadband bill, phone bill
    banking|bank > passbook, cheque, ifsc, neft, atm, fixed deposit, savings account, net banking
    tax > itr, gst, tds, form 16, pan, property tax, income tax
    insurance|policy > premium, claim, nominee, lic, mediclaim, term plan
    wallet|upi > paytm, phonepe, gpay, google pay, bhim
    debt|liability > loan, emi, udhar, mortgage
    """,
    """
    # shopping
    shop|store|dukaan|dukan|दुकान|দোকান
    shopping|खरीदारी|কেনাকাটা|kharidari|kenakata
    online order|order|ऑर्डर|অর্ডার
    delivery|delivered|डिलीवरी|ডেলিভারি
    return policy|exchange policy
    cheap|affordable|budget friendly|sasta|सस्ता|সস্তা
    expensive|costly|mehenga|mahanga|महंगा|দামি
    mall|shopping mall|मॉल|শপিং মল
    wishlist|wish list
    coupon|voucher|promo code|कूपन|কুপন
    size|नाप|माप|মাপ
    gift > present
    online shopping > amazon, flipkart, myntra, meesho, ajio, order, cart
    """,
    """
    # travel and places
    airport|हवाई अड्डा|एयरपोर्ट|বিমানবন্দর|এয়ারপোর্ট
    station|railway station|स्टेशन|স্টেশন
    bus stand|bus stop|bus station|बस अड्डा|বাস স্ট্যান্ড
    metro|subway|मेट्रो|মেট্রো
    auto|ऑटो|অটো
    autorickshaw|auto rickshaw > auto
    rickshaw|रिक्शा|রিকশা
    taxi|cab|टैक्सी|ট্যাক্সি
    map|directions|route|रास्ता|নকশা|রাস্তা
    address|pata|पता|ঠিকানা|thikana
    village|gaon|gaanv|गांव|गाँव|গ্রাম
    city|town|shahar|sheher|शहर|শহর
    temple|mandir|मंदिर|মন্দির
    mosque|masjid|मस्जिद|মসজিদ
    church|girja|गिरजाघर|গির্জা
    market|bazar|bazaar|bajar|बाज़ार|बाजार|বাজার
    park|उद्यान|पार्क|পার্ক
    zoo|चिड़ियाघर|চিড়িয়াখানা
    museum|संग्रहालय|জাদুঘর
    library|पुस्तकालय|গ্রন্থাগার|লাইব্রেরি
    river|nadi|नदी|নদী
    forest|jungle|जंगल|জঙ্গল|বন
    mountain|pahad|pahar|पहाड़|পাহাড়
    sea|ocean|samudra|समुद्र|সমুদ্র
    lake|झील|হ্রদ
    waterfall|jharna|झरना|ঝরনা
    beach|sea beach|समुद्र तट|সৈকত
    sightseeing|sight seeing|places to visit|tourist spots|घूमने की जगह|দর্শনীয় স্থান
    itinerary|travel plan|tour plan|यात्रा योजना|ভ্রমণ পরিকল্পনা
    check in|checkin|चेक इन|চেক ইন
    abroad|foreign|overseas|videsh|विदेश|বিদেশ
    embassy|consulate|दूतावास|দূতাবাস
    flight > web check in, boarding pass, layover, terminal
    train > pnr, tatkal, platform, berth, irctc, express, rajdhani, shatabdi, vande bharat
    stay|lodging > hotel, hostel, homestay, resort, lodge, airbnb, guest house
    wildlife|safari > tiger, elephant, sanctuary, national park, jungle safari
    pilgrimage|teerth|तीर्थ|তীর্থ > temple, darshan, kedarnath, badrinath, vaishno devi, tirupati, puri
    travel documents > passport, visa, ticket, boarding pass, itinerary
    """,
    """
    # study and exams
    study|studies|studying|padhai|padhna|पढ़ाई|पढ़ना|পড়াশোনা|পড়া|porashona
    student|vidyarthi|छात्र|विद्यार्थी|ছাত্র|ছাত্রী
    teacher|shikshak|शिक्षक|अध्यापक|শিক্ষক|মাস্টারমশাই
    tuition|coaching|ट्यूशन|कोचिंग|টিউশন|কোচিং
    homework|home work|assignment|गृहकार्य|होमवर्क|বাড়ির কাজ|হোমওয়ার্ক
    result|results|marks|marksheet|mark sheet|score|परिणाम|रिज़ल्ट|ফলাফল|রেজাল্ট
    syllabus|पाठ्यक्रम|सिलेबस|সিলেবাস|পাঠ্যক্রম
    admission|दाखिला|प्रवेश|ভর্তি
    scholarship|छात्रवृत्ति|বৃত্তি|স্কলারশিপ
    university|विश्वविद्यालय|বিশ্ববিদ্যালয়
    notes|class notes|नोट्स|নোটস
    question paper|previous year paper|प्रश्न पत्र|প্রশ্নপত্র
    chapter|lesson|अध्याय|पाठ|অধ্যায়
    question|sawal|सवाल|प्रश्न|প্রশ্ন
    answer|jawab|जवाब|उत्तर|উত্তর
    language|bhasha|भाषा|ভাষা
    grammar|vyakaran|व्याकरण|ব্যাকরণ
    english|angrezi|अंग्रेज़ी|अंग्रेजी|ইংরেজি
    hindi|हिंदी|हिन्दी|হিন্দি
    bengali|bangla|बांग्ला|बंगाली|বাংলা
    history|itihas|itihaas|इतिहास|ইতিহাস
    geography|bhugol|भूगोल|ভূগোল
    mathematics|maths|math|ganit|गणित|অঙ্ক|গণিত
    science|vigyan|विज्ञान|বিজ্ঞান
    physics|bhautiki|भौतिकी|পদার্থবিজ্ঞান
    chemistry|rasayan|रसायन|রসায়ন
    biology|jeev vigyan|जीव विज्ञान|জীববিজ্ঞান
    economics|arthashastra|अर्थशास्त्र|অর্থনীতি
    exam > class test, unit test, quiz, viva, mock test, admit card, hall ticket
    entrance exam|competitive exam > jee, neet, upsc, ssc, wbjee, ielts, gre
    course > lecture, syllabus, module, tutorial
    """,
    """
    # work and documents
    work|kaam|काम|কাজ
    boss|manager|मैनेजर|ম্যানেজার
    colleague|coworker|co worker|सहकर्मी|সহকর্মী
    client|customer|ग्राहक|গ্রাহক|ক্লায়েন্ট
    meeting|meetings|बैठक|मीटिंग|মিটিং|সভা
    leave|छुट्टी|chutti|chhutti|ছুটি
    report card|progress report
    presentation|slides|ppt|powerpoint|प्रस्तुति|প্রেজেন্টেশন
    spreadsheet|excel
    email|e mail|mail|ईमेल|ইমেইল
    letter|chitthi|चिट्ठी|पत्र|চিঠি
    application|आवेदन|अर्ज़ी|अर्जी|আবেদন|দরখাস্ত
    contract|agreement|अनुबंध|करारनामा|চুক্তি
    signature|sign|signed|हस्ताक्षर|সই|স্বাক্ষর
    copy|photocopy|xerox|प्रतिलिपि|জেরক্স|ফটোকপি
    scan|scanned|स्कैन|স্ক্যান
    print|printout|print out|प्रिंट|প্রিন্ট
    offer letter|appointment letter|joining letter
    experience letter|relieving letter
    resignation|resign|notice period|इस्तीफा|পদত্যাগ
    promotion|appraisal|increment|पदोन्नति|পদোন্নতি
    retirement|retire|सेवानिवृत्ति|অবসর
    training|प्रशिक्षण|প্রশিক্ষণ
    affidavit|शपथ पत्र|হলফনামা
    notary|notarised|notarized
    id proof|identity proof|पहचान पत्र|পরিচয়পত্র
    address proof|पता प्रमाण|ঠিকানার প্রমাণ
    birth certificate|जन्म प्रमाणपत्र|জন্ম সনদ
    driving licence|driving license|ड्राइविंग लाइसेंस|ড্রাইভিং লাইসেন্স
    dl > driving licence, driving license
    ration card|राशन कार्ड|রেশন কার্ড
    voter id|voter card|epic card|मतदाता पहचान पत्र|ভোটার কার্ড
    pan card|पैन कार्ड|প্যান কার্ড
    document > certificate, affidavit, agreement, deed, marksheet, aadhaar, passport, licence
    property papers > sale deed, registry, mutation, khajna, possession letter, encumbrance
    """,
    """
    # events and relationships
    party|celebration|पार्टी|दावत|পার্টি|উৎসব উদযাপন
    invitation|invite|invited|निमंत्रण|न्योता|নিমন্ত্রণ|আমন্ত্রণ
    guest|guests|mehman|मेहमान|অতিথি
    engagement|ring ceremony|सगाई|বাগদান
    reception|रिसेप्शन|বউভাত|রিসেপশন
    funeral|cremation|अंतिम संस्कार|শেষকৃত্য
    shraddha|shraddh|श्राद्ध|শ্রাদ্ধ
    puja|pooja|पूजा|পূজা|পুজো
    durga puja|durga pujo|दुर्गा पूजा|দুর্গাপূজা|দুর্গা পুজো
    diwali|deepavali|deepawali|दीवाली|दिवाली|দীপাবলি
    holi|होली|দোল
    eid|ईद|ঈদ
    christmas|xmas|क्रिसमस|বড়দিন
    new year|नया साल|नव वर्ष|নববর্ষ
    friend|friends|dost|दोस्त|मित्र|বন্ধু
    relative|relatives|rishtedar|रिश्तेदार|আত্মীয়
    family|parivar|परिवार|পরিবার
    neighbour|neighbor|padosi|पड़ोसी|প্রতিবেশী
    uncle|chacha|चाचा|मामा|কাকা|মামা
    mama|मामा|মামা
    kaka|কাকা
    aunt|aunty|chachi|mausi|mashi|pishi|चाची|मौसी|মাসি|পিসি|কাকিমা
    nephew|bhatija|भतीजा|ভাইপো
    niece|bhatiji|भतीजी|ভাইঝি
    parents|mother father|माता पिता|মা বাবা
    festival > durga puja, diwali, holi, eid, christmas, navratri, onam, pongal, chhath, rakhi, bhai phonta
    event|function > wedding, reception, engagement, birthday, anniversary, party, puja
    parents > mother, father, mom, dad
    """,
    """
    # films, series, books and music
    series|web series|tv show|सीरीज़|वेब सीरीज|সিরিজ|ওয়েব সিরিজ
    episode|एपिसोड|পর্ব
    documentary|डॉक्यूमेंट्री|তথ্যচিত্র
    trailer|teaser|ट्रेलर|ট্রেলার
    actor|actress|अभिनेता|अभिनेत्री|অভিনেতা|অভিনেত্রী
    director|निर्देशक|পরিচালক
    novel|उपन्यास|উপন্যাস
    author|writer|lekhak|लेखक|লেখক
    magazine|patrika|पत्रिका|পত্রিকা
    newspaper|akhbar|अखबार|সংবাদপত্র|খবরের কাগজ
    news|khabar|खबर|समाचार|খবর
    article|लेख|প্রবন্ধ|নিবন্ধ
    biography|autobiography|memoir|jeevani|जीवनी|আত্মজীবনী|জীবনী
    comic|comics|graphic novel|कॉमिक|কমিকস
    singer|gayak|गायक|গায়ক|শিল্পী
    album|एल्बम|অ্যালবাম
    playlist|प्लेलिस्ट|প্লেলিস্ট
    concert|gig|live show|कॉन्सर्ट|কনসার্ট
    theatre|theater|natak|नाटक|নাটক
    podcast|पॉडकास्ट|পডকাস্ট
    video|videos|वीडियो|ভিডিও
    game|games|खेल|খেলা
    sequel|part two|part 2
    ott|streaming > netflix, prime video, hotstar, jiohotstar, hoichoi, sonyliv, zee5
    music > song, album, playlist, singer, concert, raga, ghazal, bhajan, spotify
    song > ghazal, bhajan, rabindra sangeet, lullaby, qawwali
    scifi|sci fi|science fiction > space, alien, robot, time travel, dystopia
    horror > ghost, haunted, zombie, vampire, भूत, ভূত
    romance|romantic > love story, romcom
    literature > novel, poem, poetry, short story, essay
    """,
    """
    # hobbies and art
    drawing|sketching|चित्रकारी|आरेखण|আঁকা|আঁকাআঁকি
    painting|पेंटिंग|চিত্রকলা|পেইন্টিং
    photography|फोटोग्राफी|ফটোগ্রাফি
    knitting|bunai|बुनाई|বোনা
    sewing|stitching|silai|सिलाई|সেলাই
    embroidery|kadhai kaam|कढ़ाई|সূচিকর্ম
    craft|handicraft|हस्तकला|হস্তশিল্প
    dance|dancing|nritya|naach|नृत्य|नाच|নাচ|নৃত্য
    singing|गायन|গান গাওয়া
    chess|shatranj|शतरंज|দাবা
    stamp|stamps|डाक टिकट|ডাকটিকিট
    coin|coins|सिक्के|সিক্কা|মুদ্রা
    fishing|angling|মাছ ধরা
    trekking|hiking|ट्रेकिंग|ট্রেকিং
    camping|कैंपिंग|ক্যাম্পিং
    hobby|hobbies > painting, drawing, photography, knitting, gardening, chess, dance, singing, baking, pottery, origami
    craft|handwork > origami, pottery, crochet, knitting, embroidery, macrame, clay
    photography > camera, lens, tripod, aperture, shutter, exposure
    sewing|tailoring > needle, thread, fabric, tailor
    board game|indoor game > chess, ludo, carrom, scrabble
    """,
    """
    # fitness
    walk|walking|टहलना|सैर|হাঁটা
    running|jogging|jog|daud|दौड़|দৌড়
    running|jogging > run
    swim|swimming|tairna|तैरना|সাঁতার
    cycling|bicycle|साइकिल|साइकल|সাইকেল
    cycle > cycling, bicycle
    yoga|योग|योगा|যোগব্যায়াম|যোগা
    meditation|dhyan|ध्यान|ধ্যান
    gym|fitness centre|fitness center|जिम|জিম
    steps|step count
    calorie|calories|कैलोरी|ক্যালোরি
    protein|प्रोटीन|প্রোটিন
    weight loss|fat loss|vajan ghatana|वजन घटाना|ওজন কমানো
    muscle gain|bodybuilding|body building
    weight loss|muscle gain > diet, workout, exercise, calorie, protein, cardio
    strength training|weight training > squat, deadlift, bench press, dumbbell, barbell, kettlebell
    meditation|mindfulness > breathing, pranayama, meditate
    marathon > running, race, half marathon
    """,
    """
    # vehicles
    engine|इंजन|ইঞ্জিন
    brake|brakes|ब्रेक|ব্রেক
    battery|बैटरी|ব্যাটারি
    puncture|flat tyre|flat tire|पंक्चर|पंचर|পাংচার
    mechanic|मिस्त्री|मैकेनिक|মেকানিক
    garage|service centre|service center
    mileage|fuel economy|माइलेज|মাইলেজ
    helmet|हेलमेट|হেলমেট
    traffic fine|traffic challan|e challan
    number plate|registration certificate|rc book
    vehicle|गाड़ी|वाहन|যানবাহন
    car > sedan, hatchback, suv, maruti, hyundai, mahindra, fastag
    bike|two wheeler > activa, royal enfield, splendor, pulsar, helmet
    vehicle service|car service|bike service > oil change, engine oil, brake, battery, coolant, wheel alignment
    """,
    """
    # technology
    laptop|notebook computer|लैपटॉप|ল্যাপটপ
    computer|desktop|कंप्यूटर|কম্পিউটার
    charger|charging cable|चार्जर|চার্জার
    headphones|headphone|earphones|earphone|earbuds|headset|हेडफोन|ইয়ারফোন|হেডফোন
    camera|कैमरा|ক্যামেরা
    printer|प्रिंटर|প্রিন্টার
    screen|display|स्क्रीन|স্ক্রিন
    keyboard|कीबोर्ड|কিবোর্ড
    router|modem|राउटर|রাউটার
    software|सॉफ्टवेयर|সফটওয়্যার
    app|apps|ऐप|অ্যাপ
    website|web site|वेबसाइट|ওয়েবসাইট
    login|log in|sign in|signin|लॉगिन|লগইন
    username|user id|userid
    backup|back up|बैकअप|ব্যাকআপ
    update|upgrade|अपडेट|আপডেট
    virus|malware|वायरस|ভাইরাস
    download|डाउनलोड|ডাউনলোড
    data plan|mobile data|data pack
    sim|sim card|सिम|সিম
    artificial intelligence|ai|machine learning
    ott password|wifi password|wi fi password
    power bank|powerbank
    power cut|powercut|load shedding|बिजली कटौती|লোডশেডিং
    computer|hardware > laptop, monitor, keyboard, mouse, ram, ssd, hard disk, printer, webcam
    account security|security > password, otp, two factor, cvv
    storage > ssd, hard disk, pen drive, memory card, cloud
    social media > whatsapp, facebook, instagram, youtube, twitter, linkedin, telegram
    """,
    """
    # weather and seasons
    weather|mausam|मौसम|আবহাওয়া
    summer|garmi|गर्मी|गर्मियों|গ্রীষ্ম|গরমকাল
    winter|sardiyon|सर्दियों|ठंड|शीतकाल|শীতকাল
    monsoon|rainy season|varsha|वर्षा|मानसून|বর্ষা
    autumn|शरद|শরৎ
    basant|spring season|वसंत|বসন্ত
    storm|cyclone|toofan|तूफान|ঝড়|ঘূর্ণিঝড়
    flood|floods|baadh|बाढ़|বন্যা
    earthquake|bhukamp|भूकंप|ভূমিকম্প
    temperature|तापमान|তাপমাত্রা
    humidity|नमी|আর্দ্রতা
    fog|kohra|कोहरा|কুয়াশা
    snow|snowfall|barf|बर्फ|তুষার
    umbrella|chhata|chata|छाता|ছাতা
    raincoat|रेनकोट|রেইনকোট
    rainwear > umbrella, raincoat, gumboots
    winter wear|winter clothes|woollens > sweater, jacket, shawl, muffler, gloves, thermals, blanket, quilt
    natural disaster > flood, earthquake, cyclone, landslide, drought
    """,
    """
    # clothing
    clothes|kapde|kapda|कपड़े|कपड़ा|জামাকাপড়|কাপড়
    shirt|kameez|कमीज़|कमीज|শার্ট
    trousers|pants|pant|पतलून|पैंट|প্যান্ট
    saree|sari|साड़ी|শাড়ি
    kurta|कुर्ता|पंजाबी कुर्ता|পাঞ্জাবি
    dhoti|धोती|ধুতি
    sweater|pullover|स्वेटर|সোয়েটার
    jacket|coat|जैकेट|জ্যাকেট
    shoes|shoe|joote|juta|जूते|जूता|জুতো|জুতা
    socks|मोज़े|मोजे|মোজা
    bag|handbag|backpack|थैला|बैग|ব্যাগ
    wallet|purse|बटुआ|পার্স|মানিব্যাগ
    belt|बेल्ट|বেল্ট
    tailor|darzi|दर्जी|দর্জি
    wristwatch|clock|घड़ी|ঘড়ি|ghadi
    gold > sona, सोना, সোনা
    sona|सोना|সোনা > gold
    silver|chandi|चांदी|রুপো
    ghadi|घड़ी|ঘড়ি > watch
    accessories > belt, wallet, bag, sunglasses, cap, tie, scarf
    innerwear > vest, socks, briefs, bra
    ethnic wear > saree, kurta, sherwani, lehenga, dhoti, salwar, dupatta
    """,
    """
    # pets
    bird|birds|pakshi|chidiya|पक्षी|चिड़िया|পাখি
    parrot|tota|तोता|টিয়া
    fish tank|aquarium|एक्वेरियम|অ্যাকোয়ারিয়াম
    rabbit|khargosh|खरगोश|খরগোশ
    cow|gaay|गाय|গরু
    vet|veterinary|veterinarian|पशु चिकित्सक|পশু চিকিৎসক
    dog food|cat food|pet food
    deworming|deworm
    pet > rabbit, parrot, goldfish, hamster
    dog > labrador, german shepherd, pug, pomeranian
    pet care > vet, deworming, grooming, leash, kennel, litter, pet food, rabies
    """,
    """
    # garden
    flower|flowers|phool|फूल|ফুল
    tree|trees|ped|पेड़|বৃক্ষ
    leaf|patta|पत्ता|पत्ती|পাতা
    seed|seeds|बीज|বীজ
    soil|mitti|मिट्टी|মাটি
    fertiliser|fertilizer|manure|khaad|खाद|সার দেওয়া
    flowerpot|flower pot|plant pot|गमला|টব
    watering|water the plants|सिंचाई|পানি দেওয়া|জল দেওয়া
    rose|गुलाब|গোলাপ
    gulab > rose
    marigold|genda|गेंदा|গাঁদা
    jasmine|chameli|mogra|चमेली|मोगरा|জুঁই
    lawn|grass|घास|ঘাস
    flower|flowers > rose, marigold, jasmine, lily, orchid, hibiscus, sunflower, lotus
    plant|houseplant|indoor plant > tulsi, aloe vera, money plant, snake plant, cactus, succulent, fern, bonsai
    gardening tools > spade, trowel, pruner, hose, watering can, flowerpot
    """,
)
