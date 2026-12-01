# JS Server (APK)

ফোনে .js সার্ভার চালানোর অ্যাপ (nodejs-mobile, Node 18)। Termux লাগে না।

## বিল্ড ও অটো আপডেট
main-এ push করলে Actions সাইন করা APK বানিয়ে `v<N>` ট্যাগে Release করে (N = বিল্ড নম্বর = versionCode)। ইনস্টল করা অ্যাপ প্রতি ১৫ মিনিটে (অ্যাপ বন্ধ থাকলেও) নতুন ট্যাগ খোঁজে, নোটিফিকেশন দেয়, আর Wi-Fi তে নিজে ডাউনলোড করে ইনস্টল করে। রিলিজে `JSServer.apk` নামটাই থাকতে হবে। রিপো public থাকতে হবে।

## Telephone (chat server)
`app/src/main/assets/chat/`: `server.js` (ফাইল, Drive), `tel.js` (Telephone API), `ui.html` (screen)। `ui.html` আর `raseledutools.github.io/telephone/index.html` হুবহু একই ফাইল, একটা বদলালে অন্যটাতেও কপি করুন।
- লগইন: ফোন নম্বর + PIN (প্রথমবারের PIN-ই থাকে)।
- Drive যুক্ত থাকলে সব upload (ছবি ও status সহ) Drive-এ যায়, তারপর ফোন থেকে মোছে। ব্যর্থ হলে আবার চেষ্টা হয়। "Delete for everyone", status মোছা বা ২৪ ঘণ্টা পার হলে Drive থেকেও মোছে। ছবি ও status Drive-এ private থাকে, ফোনের server দিয়ে দেখায়; video/audio/file link দিয়ে সরাসরি Drive থেকে খোলে।
- ডাটা: `telephone.json` ও `uploads/`। কেউ PIN ভুলে গেলে ওই ফাইলের `users` থেকে তার নম্বর মুছতে হবে (সার্ভার বন্ধ রেখে)।
- মোবাইল ডাটায় call না লাগলে `server.js`-এর পাশে `turn.json` দিন: `[{"urls":["turn:..."],"username":"...","credential":"..."}]`
- APK আপডেটের পর সার্ভার একবার বন্ধ করে আবার চালু করুন।

## ব্যবহার
1. অ্যাপ খুলুন। `chat` সার্ভারটা আগে থেকেই আছে (আপনার server.js)।
2. "চালু" চাপুন। নোটিফিকেশনে "JS Server চলছে" দেখাবে।
3. "বাইরের লিংক" টিক দেওয়া থাকলে একটা https লিংক তৈরি হয়, যেটা মোবাইল ডাটাতেও চলে (localhost.run / serveo.net দিয়ে)। একই WiFi-র ফোন http://IP:3000-ও ব্যবহার করতে পারে। লিংক প্রতিবার বদলায়।
4. নতুন সার্ভার: "＋ .js / .zip যোগ করুন"। zip-এ node_modules থাকলে চলবে।
   স্ক্রিপ্ট `process.env.PORT` পড়লে অ্যাপের Port ঘর কাজ করবে।
5. "ব্যাটারি" চেপে JS Server-কে "Don't optimize" দিন, নইলে Android ব্যাকগ্রাউন্ডে বন্ধ করে দিতে পারে।

সার্ভারের ডাটা (messages.json, uploads/) অ্যাপের ভেতরের ফোল্ডারে থাকে।
