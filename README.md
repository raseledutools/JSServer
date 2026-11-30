# JS Server (APK)

ফোনে .js সার্ভার চালানোর অ্যাপ (nodejs-mobile, Node 18)। Termux লাগে না।

## বিল্ড
GitHub-এ push করলে Actions নিজে APK বানায়। শেষ হলে Releases → "Latest APK" থেকে `JSServer.apk` নামিয়ে ইনস্টল করুন।

## ব্যবহার
1. অ্যাপ খুলুন। `chat` সার্ভারটা আগে থেকেই আছে (আপনার server.js)।
2. "চালু" চাপুন। নোটিফিকেশনে "JS Server চলছে" দেখাবে।
3. "বাইরের লিংক" টিক দেওয়া থাকলে একটা https লিংক তৈরি হয়, যেটা মোবাইল ডাটাতেও চলে (localhost.run / serveo.net দিয়ে)। একই WiFi-র ফোন http://IP:3000-ও ব্যবহার করতে পারে। লিংক প্রতিবার বদলায়।
4. নতুন সার্ভার: "＋ .js / .zip যোগ করুন"। zip-এ node_modules থাকলে চলবে।
   স্ক্রিপ্ট `process.env.PORT` পড়লে অ্যাপের Port ঘর কাজ করবে।
5. "ব্যাটারি" চেপে JS Server-কে "Don't optimize" দিন, নইলে Android ব্যাকগ্রাউন্ডে বন্ধ করে দিতে পারে।

সার্ভারের ডাটা (messages.json, uploads/) অ্যাপের ভেতরের ফোল্ডারে থাকে।
