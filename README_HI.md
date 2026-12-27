# AI Smart Gallery Organizer — Android 15 (Offline AI update)

यह प्रोजेक्ट Dashboard v1.1 पर आधारित है। अब तस्वीरों की पहचान फोन पर bundled Google ML Kit image-labeling model से होती है। AI पहचान के लिए OpenAI API key, backend या इंटरनेट कनेक्शन की जरूरत नहीं है। पहचान फोन पर होती है; फोटो AI server पर upload नहीं होती।

## इस अपडेट में
- Android के MediaStore से फोटो और वीडियो पढ़े जाते हैं।
- हर batch में अधिकतम 5 media items process होते हैं।
- फोटो के लिए on-device ML Kit image labeling और Latin/Devanagari OCR।
- OCR में Reserve Bank of India/RBI/रुपये जैसे संकेत और नोट की denomination साथ मिलने पर भारतीय नोट की पहचान।
- वीडियो के लिए लगभग 1 सेकंड के आसपास का एक frame पहचान के लिए लिया जाता है; पूरा वीडियो analyze नहीं होता।
- GIF को image collection से पढ़ा जाता है और सामान्य image decoding में पहला frame इस्तेमाल होता है।
- Confidence 0.75 से कम होने पर rename नहीं होगा; पुराना नाम रखा जाएगा।
- मूल फाइल का नाम बदलने की कोशिश होती है; copy नहीं बनाई जाती और फाइल delete नहीं होती।
- Dashboard और आखिरी 200 History records सुरक्षित रखे गए हैं।
- WorkManager periodic scan लगभग 15 मिनट के interval पर schedule होता है; Android इसे battery के कारण देर से चला सकता है।

## जरूरी सावधानियाँ
- ML Kit labels सामान्य वस्तुओं/दृश्यों के लिए हैं; यह इंसान जैसी विस्तृत समझ वाला generative AI नहीं है। कभी-कभी label सामान्य या गलत हो सकता है।
- Video में केवल एक frame और GIF में सामान्यतः पहला frame देखा जाता है; इसलिए पूरी clip की कहानी/गतिविधि की गारंटी नहीं है।
- Confidence कम होने पर ऐप पुराना नाम रखता है।
- Android 11+ में दूसरी apps की बनाई हुई files rename करने के लिए system consent की जरूरत पड़ सकती है। इस starter version में पूर्ण rename-consent flow शामिल नहीं है; इसलिए कुछ files rename न हो पाएं।
- Android 14/15 में ऐप केवल उन्हीं photos/videos को देख सकता है जिनकी permission आपने दी है।
- Background scanning Android के WorkManager/battery restrictions के अधीन है।

## Build
1. Android Studio में इस पूरे folder को खोलें।
2. Gradle Sync करें। पहली बार ML Kit dependency डाउनलोड करने के लिए इंटरनेट चाहिए।
3. Android 15 फोन पर install/run करें।
4. पहले कुछ non-important sample photos पर manual batch test करें। सही rename और History जाँचने के बाद ही background scanning चालू करें।

## तकनीकी विवरण
- Kotlin, Android SDK 35, min SDK 29
- WorkManager (network constraint हटाया गया; on-device scan offline चल सकता है)
- Google ML Kit bundled image-labeling + Latin/Devanagari text-recognition models
- MediaStore images/videos; GIF image collection में शामिल
- Dashboard/History v1.1 बरकरार


## संस्करण 1.4 — Android 14/15 permission और scan queue सुधार
- Full gallery scan शुरू करने से पहले Images और Videos दोनों की पूर्ण अनुमति जाँची जाती है। केवल selected-photo permission होने पर ऐप स्पष्ट संदेश देता है।
- MediaStore items पुराने से नए क्रम में लिए जाते हैं ताकि scan आगे बढ़े।
- किसी एक inaccessible/failed item को attempted list में रखा जाता है, ताकि वही item हर batch में queue को रोक न दे।
- प्रत्येक batch अभी भी अधिकतम 5 items process करता है; periodic WorkManager Android battery restrictions के अधीन है।
- Full gallery scan के लिए Android permission dialog में "Allow all" चुनना जरूरी है। Selected-only access में बाकी gallery दिखाई नहीं देगी।

- v1.4 में processed-media सूची की नई version key है, इसलिए पुराने संस्करण में कम confidence के कारण छूटी हुई files नई OCR logic से दोबारा जाँची जा सकेंगी।
