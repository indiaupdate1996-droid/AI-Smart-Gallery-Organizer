# AI Smart Gallery Organizer — Android 15 starter

यह Android Studio का शुरुआती प्रोजेक्ट है। ऐप MediaStore से तस्वीरें/वीडियो पढ़ता है, हर batch में अधिकतम 5 items चुनता है, ऑनलाइन AI से preview की पहचान करवाता है और Android MediaStore के जरिए **मूल फाइल** का नाम बदलता है। GIF को image की तरह पढ़ा जाता है और उसका पहला frame AI को भेजा जाता है। वीडियो के लिए लगभग 1 सेकंड के आसपास का एक frame भेजा जाता है; पूरा वीडियो अपलोड नहीं होता।

## महत्वपूर्ण सीमाएँ
- Android बैटरी बचाने के लिए WorkManager के 15-मिनट वाले periodic काम को देर से चला सकता है। यह लगातार/हर मिनट चलने की गारंटी नहीं है।
- ऐप केवल उस मीडिया को देख सकता है जिसकी अनुमति Android ने दी है। Android 14/15 में अगर आपने केवल चुनिंदा फोटो/वीडियो चुने हैं, तो केवल वही उपलब्ध होंगे।
- नाम बदलना MediaStore update से होता है। कुछ cloud-only, read-only या दूसरे ऐप द्वारा नियंत्रित फाइलें rename नहीं हो पाएँगी।
- AI को preview image इंटरनेट पर आपके backend के जरिए भेजी जाती है। निजी/संवेदनशील फोटो स्कैन न करें। AI API पर शुल्क लग सकता है।
- पहली रिलीज में ऐप फाइलें delete या move नहीं करता। फोल्डर में वर्गीकरण अगला चरण है।
- यह starter app है; AI backend URL और token configure तथा Android Studio से build करना जरूरी है।

## 1. Backend सेटअप
1. `backend` फोल्डर को HTTPS hosting पर deploy करें (उदाहरण: अपना VPS/Render/Railway जैसी सेवा)।
2. `npm install` चलाएँ।
3. Environment variables सेट करें: `OPENAI_API_KEY` और `APP_ACCESS_TOKEN`। `.env.example` नमूना है।
4. `npm start` चलाएँ। Server पर `/health` और `/analyze` endpoints उपलब्ध होंगे।
5. Production में HTTPS अनिवार्य रखें। APP_ACCESS_TOKEN को मजबूत random value रखें। व्यक्तिगत उपयोग के MVP में token app में configure होगा; बड़े पैमाने पर वितरण से पहले user authentication/rate limits जोड़ें क्योंकि app binary से token निकाला जा सकता है।

## 2. Android ऐप सेटअप
1. Android Studio में इस पूरे folder को Open करें।
2. `app/build.gradle.kts` में `AI_BACKEND_URL` को अपने backend के `https://your-domain/analyze` URL और `AI_BACKEND_TOKEN` को backend के `APP_ACCESS_TOKEN` से बदलें।
3. Gradle Sync करें और Android 15 फोन पर Run करें।
4. ऐप में media access दें और **Allow access & start scanning** दबाएँ।

ध्यान दें: यह starter build अभी MediaStore rename का प्रयास करता है। Android दूसरे ऐप्स की बनाई हुई media files को बदलने से पहले system user-consent मांग सकता है; इस शुरुआती build में उस consent dialog का पूरा flow अभी शामिल नहीं है। इसलिए कुछ पुरानी files का rename असफल हो सकता है। अगले implementation step में हम Android 11+ write-consent screen जोड़ेंगे; बिना उस अनुमति के app को rename की सफलता नहीं माननी चाहिए।

## 3. उपयोग
- Start: 15 मिनट या उससे अधिक अंतराल पर अधिकतम 5 media items प्रति batch।
- Scan a small batch now: एक batch queue करता है।
- Pause: periodic और queued one-time work रोकता है।
- स्कैन की गई items की IDs फोन में locally रखी जाती हैं ताकि बार-बार rename न हों।

## तकनीकी विवरण
- Kotlin, Android SDK 35, min SDK 29
- WorkManager + Network constraint
- MediaStore images/videos; GIF image collection में शामिल
- Video preview: MediaMetadataRetriever से एक frame
- Online vision analysis: OpenAI `gpt-4.1-mini` via server-side Node.js backend

## संस्करण 1.1: Scan Activity Dashboard
- ऐप में Scanned, Renamed और Failed के कुल आँकड़े दिखते हैं।
- हर कोशिश का पुराना नाम, नया नाम, स्थिति, समय और विफलता का कारण History में दिखता है।
- Dashboard खुले रहने पर लगभग हर 3 सेकंड में अपडेट होता है।
- History के आखिरी 200 रिकॉर्ड फोन पर रखे जाते हैं।

महत्वपूर्ण: इस अपडेट में Dashboard/History जोड़े गए हैं। ऑनलाइन AI Rename चालू करने से पहले `app/build.gradle.kts` में `AI_BACKEND_URL` और `AI_BACKEND_TOKEN` को अपने तैनात सुरक्षित backend के सही मानों से सेट करना आवश्यक है। अभी दिए गए placeholder URL के साथ AI अनुरोध सफल नहीं होगा। ऐप को तब तक Background Scanning पर न छोड़ें।
